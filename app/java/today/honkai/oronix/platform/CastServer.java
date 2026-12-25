package today.honkai.oronix.platform;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.OronixClipProvider;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.SurfaceSinkArbiter;
import today.honkai.oronix.display.SurfaceSinkArbiterLogic;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.ModifierRailLogic;
import today.honkai.oronix.x11.ClipboardLogic;
import today.honkai.oronix.x11.DndBridge;
import today.honkai.oronix.x11.WaylandClipboardBridge;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Production Aquicast v1/v1.3 emitter:
 * 127.0.0.1 / opt-in LAN HTTP/WebSocket server + single shared dynamic 1..4 window atlas MediaCodec
 * encoder (H.264/HEVC) with 1-to-N zero-copy multi-browser fan-out, multi-workspace attribution &
 * routing, independent per-session non-blocking CastWriters (8 frames / 2 MiB Drop-to-Next-IDR),
 * and multi-session input/IME/clipboard isolation.
 * Zero threads and zero MediaCodec/EGL resources while stopped.
 */
public final class CastServer {
    public static final String TAG = "OronixCast";
    public static final int DEFAULT_PORT = CastProtocolLogic.DEFAULT_PORT;

    private static final int SO_SNDBUF_BYTES = 262144;
    private static final long SLOW_WRITE_NS = 100_000_000L;
    private static final long STALL_DISCONNECT_NS = 3_000_000_000L;
    private static final long CLIP_ECHO_WINDOW_NS = 2_000_000_000L;
    private static final long CLIP_IMG_ECHO_WINDOW_NS = 500_000_000L;
    private static final long SYNC_COOLDOWN_MS = 250L;
    private static final long CHOOSER_PARENT_TTL_MS = 5_000L;
    private static final long PENDING_LAUNCH_TTL_MS = 30_000L;
    private static final long FALLBACK_LAUNCH_TTL_MS = 12_000L;
    private static final int MAX_PENDING_WS_LAUNCHES = 16;
    private static final int MAX_CLIENT_CONNS = 16;
    private static final int MAX_HTTP_HEADERS = 128;
    private static final int MAX_PENDING_DROP_BATCHES = 8;
    private static final int MAX_CONCURRENT_CLIP_IMAGE_UPLOADS = 2;
    private static final int DROP_IO_BUF_BYTES = 65536;
    private static final String JSON_MIME = "application/json; charset=utf-8";
    private static final String STREAM_PAUSED_DESKTOP_JSON =
        "{\"t\":\"stream_paused\",\"reason\":\"local_desktop\"}";
    private static final long DESKTOP_PAUSE_SYNC_WAIT_MS = 150L;
    private static final String CSP_HEADER =
        "default-src 'self' 'unsafe-inline'; connect-src 'self' ws: wss:; img-src 'self' data: blob:; media-src 'self' blob:;";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ClientSession[] EMPTY_SESSIONS = new ClientSession[0];

    private static final Object INST_LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> STATUS_LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile CastServer active;

    private final Context appCtx;
    private final String token;
    private final ServerSocket server;
    private final int boundPort;
    private final boolean lanHttpActive;
    private volatile String cachedLanIp;
    private final CodecProbe avcProbe;
    private final CodecProbe hevcProbe;
    private final boolean hevcSupported;
    private final ExecutorService ctrlExec;
    private volatile Thread ctrlThread;
    private final Thread acceptThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean running = true;

    /* Lock hierarchy (NON-NEGOTIABLE): encoderLock -> clientLock -> inputLock.
     * Leaf locks (workspaceLock, chooserParentLock, syncLock, clipLock, dropLock, launchLock, resizeLock)
     * MUST NEVER acquire any parent lock, nest inside each other, or perform blocking I/O. */
    private final Object clientLock = new Object();
    private final List<ClientSession> sessions = new ArrayList<>();
    private volatile ClientSession[] sessionSnapshot = EMPTY_SESSIONS;
    private final AtomicLong sessionSeqGen = new AtomicLong(1L);
    private final AtomicLong interactSeq = new AtomicLong(1L);
    private final AtomicInteger activeClientConns = new AtomicInteger(0);
    private final Set<Socket> activeHttpSockets = ConcurrentHashMap.newKeySet();

    private final Object encoderLock = new Object();
    private MediaCodec codec;
    private Surface inputSurface;
    private Thread drainThread;
    private volatile long encoderGen;
    private volatile long sinkOwnerToken = 0L;
    private long arbiterLeaseId = 0L;
    private long suspendedArbiterLeaseId = 0L;
    private volatile boolean pausedByDesktop = false;
    private final SurfaceSinkArbiter.OwnerCallbacks arbiterCallbacks =
        new SurfaceSinkArbiter.OwnerCallbacks() {
            @Override
            public void onSuspended(int byOwner) {
                pauseVideoStreamForLocalDesktopInternal(false);
            }

            @Override
            public void onResumed(long leaseId) {
                resumeVideoStreamFromLocalDesktopInternal(leaseId);
            }
        };
    private volatile String curProfile;
    private int curCanvasW;
    private int curCanvasH;
    private int curFps;
    private volatile byte[] cachedConfig;
    private final CastAtlasLogic.Planner atlasPlanner = new CastAtlasLogic.Planner();
    private volatile CastAtlasLogic.AtlasLayout curLayout;
    private volatile boolean viewportActive;
    private volatile boolean viewportReopenPending;
    private final AtomicLong viewportReopenSeq = new AtomicLong(0L);
    private Runnable pendingViewportReopenRunnable;
    private final Set<Integer> streamingWinIds = new HashSet<>();

    private final AtomicLong encodedFrames = new AtomicLong(0L);
    private final AtomicLong streamSeq = new AtomicLong(0L);
    private volatile long lastEncLatUs;

    /* Leaf lock for coalesced sync/IDR cooldown (never nests encoderLock/clientLock/inputLock). */
    private final Object syncLock = new Object();
    private long lastSyncReqMs;
    private boolean pendingDelayedSync;
    private final Runnable delayedSyncTask = () -> {
        synchronized (syncLock) {
            pendingDelayedSync = false;
        }
        if (running) requestSyncAndResubmitAsync(null);
    };

    private final Object launchLock = new Object();
    private long lastLaunchMs;

    private final Object inputLock = new Object();
    private final Map<ClientSession, Map<Integer, Set<Integer>>> pressedKeysBySession = new HashMap<>();
    private ClientSession focusedSession;
    private volatile int focusedWinId;
    private int lastKeyMods;
    private int lastKeyLocked;
    private ClientSession lockedSession;
    private int lockedPtrWinId;
    private int lastWheelWinId;
    private float lastWheelPx = Float.NaN;
    private float lastWheelPy = Float.NaN;

    /* Leaf lock for PortalFileChooser logical parent attachment (never nests encoderLock/clientLock/inputLock). */
    private final Object chooserParentLock = new Object();
    private final Map<Integer, Integer> logicalParentByWinId = new HashMap<>();
    private int pendingChooserParentWinId;
    private String pendingChooserInstId = "";
    private long pendingChooserAtMs;
    private Set<Integer> pendingChooserExistingWinIds = Collections.emptySet();

    /* Leaf lock for 4-tier window workspace attribution (never nests encoderLock/clientLock/inputLock/chooserParentLock). */
    private final Object workspaceLock = new Object();
    private final Map<Integer, Integer> winWorkspaceByWinId = new HashMap<>();
    private final Set<Integer> explicitlyMovedWinIds = new HashSet<>();
    private final List<PendingWsLaunch> pendingWsLaunches = new ArrayList<>();
    private final Map<Integer, PendingWsLaunch> fallbackConsumedLaunchByWinId = new HashMap<>();
    private volatile Set<Integer> lastKnownOpenWinIds = Collections.emptySet();

    private final Object resizeLock = new Object();
    private final Map<Integer, PendingResize> pendingResizes = new HashMap<>();
    private final Runnable applyResizesOnMain = this::flushPendingResizesFromMain;

    private final Object clipLock = new Object();
    private long clipSeq;
    private String lastClientClipText;
    private long lastClientClipNs;
    private String lastGuestClipText;
    private long lastGuestClipNs;
    private String lastClientClipImgMime;
    private long lastClientClipImgBytes;
    private long lastClientClipImgNs;
    private String lastGuestClipImgFile;
    private long lastGuestClipImgNs;
    private GuestClipImage latestGuestClipImg;
    private final AtomicInteger activeClipImageUploads = new AtomicInteger(0);

    private final Object dropLock = new Object();
    private final Map<String, DropBatch> dropBatches = new HashMap<>();
    private final AtomicInteger activeDropUploads = new AtomicInteger(0);
    private long nextDropExpiryAtMs;
    private final Runnable dropExpiryTickOnMain = this::dispatchDropBatchExpiryFromMain;

    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int id, String title, String appId, String instanceId) {
            dispatchWindowReconcileFromMain();
        }
        @Override public void onWindowClosed(int id) {
            synchronized (inputLock) {
                if (lockedPtrWinId == id) {
                    lockedSession = null;
                    lockedPtrWinId = 0;
                }
                if (focusedWinId == id) {
                    focusedSession = null;
                    focusedWinId = 0;
                    lastKeyMods = 0;
                }
                releaseWindowPressedKeysAllSessionsLocked(id);
            }
            pruneLogicalParentForClosedWindow(id);
            pruneWorkspaceForClosedWindow(id);
            dispatchWindowReconcileFromMain();
        }
        @Override public void onWindowChanged(int id) {
            dispatchWindowReconcileFromMain();
        }
    };

    private static final class CodecProbe {
        final boolean hwSupported;
        final CastAtlasLogic.EncoderCaps caps;
        final MediaCodecInfo.VideoCapabilities videoCaps;

        CodecProbe(boolean hwSupported, CastAtlasLogic.EncoderCaps caps,
                   MediaCodecInfo.VideoCapabilities videoCaps) {
            this.hwSupported = hwSupported;
            this.caps = caps != null ? caps : CastAtlasLogic.DEFAULT_CAPS;
            this.videoCaps = videoCaps;
        }
    }

    private static final class PendingResize {
        final String viewKey;
        final int w;
        final int h;
        final double scale;
        PendingResize(String viewKey, int w, int h, double scale) {
            this.viewKey = viewKey != null ? viewKey : "";
            this.w = w;
            this.h = h;
            this.scale = scale;
        }
    }

    private static final class PendingWsLaunch {
        final int targetWs;
        final String instId;
        final String appKey;
        final String appName;
        final long createdAtMs;
        final Set<Integer> existingWinIds;

        PendingWsLaunch(int targetWs, String instId, String appKey, String appName,
                        long createdAtMs, Set<Integer> existingWinIds) {
            this.targetWs = CastProtocolLogic.normalizeWorkspaceId(targetWs);
            this.instId = instId != null ? instId : "";
            this.appKey = appKey != null ? appKey : "";
            this.appName = appName != null ? appName : "";
            this.createdAtMs = createdAtMs;
            this.existingWinIds = existingWinIds != null ? existingWinIds : Collections.emptySet();
        }
    }

    private static final class PreemptedLock {
        final ClientSession session;
        final int winId;
        PreemptedLock(ClientSession session, int winId) {
            this.session = session;
            this.winId = winId;
        }
    }

    private static final class BadHttpHeaderException extends IOException {
        BadHttpHeaderException(String msg) { super(msg); }
    }

    private static final class DropFileHandle {
        final File file;
        final FileDescriptor fd;

        DropFileHandle(File file, FileDescriptor fd) {
            this.file = file;
            this.fd = fd;
        }
    }

    private static final class GuestClipImage {
        final long seq;
        final String fileName;
        final String mime;
        final long sizeBytes;

        GuestClipImage(long seq, String fileName, String mime, long sizeBytes) {
            this.seq = seq;
            this.fileName = fileName;
            this.mime = mime;
            this.sizeBytes = sizeBytes;
        }
    }

    private static final class DropBatch {
        final String batchId;
        final String dirName;
        final File dndRoot;
        final File stageDir;
        final String instId;
        final int winId;
        final double logicalX;
        final double logicalY;
        final int count;
        long lastActivityMs;
        long reservedBytes;
        final boolean[] claimed;
        final boolean[] completed;
        final File[] hostFiles;
        final String[] guestPaths;
        final String[] mimes;
        int completedCount;
        int inFlightCount;
        boolean delivered;
        boolean aborted;

        DropBatch(String batchId, String dirName, File dndRoot, File stageDir,
                  String instId, int winId, double logicalX, double logicalY,
                  int count, long nowMs) {
            this.batchId = batchId;
            this.dirName = dirName;
            this.dndRoot = dndRoot;
            this.stageDir = stageDir;
            this.instId = instId;
            this.winId = winId;
            this.logicalX = logicalX;
            this.logicalY = logicalY;
            this.count = count;
            this.lastActivityMs = nowMs;
            this.claimed = new boolean[count];
            this.completed = new boolean[count];
            this.hostFiles = new File[count];
            this.guestPaths = new String[count];
            this.mimes = new String[count];
        }
    }

    private static final class WsFrame {
        final boolean fin;
        final int opcode;
        final byte[] payload;
        WsFrame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private final class ClientSession {
        final Socket sock;
        final OutputStream out;
        final String clientId;
        final String viewKey;
        final List<String> supportedProfiles;
        final String initialProfile;
        final String peerIp;
        final CastProtocolLogic.OutboundQueue queue = new CastProtocolLogic.OutboundQueue();
        private final Object viewLock = new Object();
        private String mode;
        private int vw;
        private int vh;
        private double dpr;
        private int cols;
        private List<Integer> visibleWinIds;
        private int pinWinId;
        private boolean visibleReported;
        private volatile int workspaceId = CastProtocolLogic.DEFAULT_WORKSPACE;
        volatile long lastInteractSeq;
        volatile boolean alive = true;
        volatile boolean registered;
        volatile boolean activated;
        volatile boolean launcherAllowed;
        volatile long lastAppListReqMs;
        volatile long lastKeyframeReqMs;
        volatile boolean needsConfigResync;
        volatile long writeStartNs;
        volatile long lastRxMs = SystemClock.uptimeMillis();
        volatile long lastPingTxMs = SystemClock.uptimeMillis();
        private Thread writerThread;

        ClientSession(Socket sock, OutputStream out, String clientId, long sessionSeq,
                      List<String> supportedProfiles, String initialProfile, String peerIp,
                      boolean launcherAllowed, String mode, int vw, int vh, double dpr,
                      int pinWinId, int workspaceId) {
            this.sock = sock;
            this.out = out;
            this.clientId = clientId != null ? clientId : "";
            this.viewKey = !this.clientId.isEmpty() ? this.clientId : ("legacy-" + sessionSeq);
            this.supportedProfiles = supportedProfiles != null
                ? Collections.unmodifiableList(new ArrayList<>(supportedProfiles))
                : Collections.emptyList();
            this.initialProfile = initialProfile != null ? initialProfile : CastProtocolLogic.PROFILE_ATLAS_H264;
            this.peerIp = peerIp != null ? peerIp : "";
            this.launcherAllowed = launcherAllowed;
            this.mode = CastProtocolLogic.normalizeClientMode(mode);
            this.vw = Math.max(0, vw);
            this.vh = Math.max(0, vh);
            this.dpr = (Double.isFinite(dpr) && dpr > 0.0) ? dpr : 1.0;
            this.cols = 1;
            this.pinWinId = Math.max(0, pinWinId);
            this.visibleReported = this.pinWinId > 0;
            this.workspaceId = CastProtocolLogic.normalizeWorkspaceId(workspaceId);
            this.visibleWinIds = this.pinWinId > 0
                ? Collections.singletonList(this.pinWinId)
                : Collections.emptyList();
            this.lastInteractSeq = interactSeq.incrementAndGet();
        }

        int getWorkspaceId() {
            return workspaceId;
        }

        void touchInteract() {
            lastInteractSeq = interactSeq.incrementAndGet();
        }

        void seedFromHello(CastProtocolLogic.ControlMessage hello) {
            if (hello == null) return;
            synchronized (viewLock) {
                this.mode = CastProtocolLogic.normalizeClientMode(hello.mode);
                this.vw = Math.max(0, hello.vw);
                this.vh = Math.max(0, hello.vh);
                this.dpr = (Double.isFinite(hello.dpr) && hello.dpr > 0.0) ? hello.dpr : 1.0;
                this.cols = 1;
                this.pinWinId = Math.max(0, hello.pinWinId);
                this.visibleReported = this.pinWinId > 0;
                this.visibleWinIds = this.pinWinId > 0
                    ? Collections.singletonList(this.pinWinId)
                    : Collections.emptyList();
            }
        }

        boolean applyViewport(CastProtocolLogic.ControlMessage msg) {
            if (msg == null) return false;
            boolean changed;
            synchronized (viewLock) {
                String nextMode = msg.hasMode ? CastProtocolLogic.normalizeClientMode(msg.mode) : this.mode;
                int reqW = msg.w > 0 ? msg.w : msg.vw;
                int reqH = msg.h > 0 ? msg.h : msg.vh;
                int nextVw = (reqW > 0 && reqH > 0) ? reqW : this.vw;
                int nextVh = (reqW > 0 && reqH > 0) ? reqH : this.vh;
                double nextDpr = (Double.isFinite(msg.dpr) && msg.dpr > 0.0) ? msg.dpr : this.dpr;
                int nextCols = CastProtocolLogic.MODE_WINDOW.equals(nextMode) ? 1 : ((msg.cols == 2) ? 2 : 1);
                int nextWs = msg.hasWs ? CastProtocolLogic.normalizeWorkspaceId(msg.ws) : this.workspaceId;
                List<Integer> nextVisible;
                boolean nextVisibleReported;
                if (msg.hasVisible) {
                    nextVisibleReported = true;
                    nextVisible = (msg.visible != null && !msg.visible.isEmpty())
                        ? Collections.unmodifiableList(new ArrayList<>(msg.visible))
                        : Collections.emptyList();
                } else if (msg.hasWs) {
                    nextVisibleReported = false;
                    nextVisible = Collections.emptyList();
                } else {
                    nextVisibleReported = this.visibleReported;
                    nextVisible = this.visibleWinIds;
                }
                int nextPin = CastProtocolLogic.MODE_WINDOW.equals(nextMode)
                    ? (!nextVisible.isEmpty() ? nextVisible.get(0) : 0)
                    : 0;
                changed = !nextMode.equals(this.mode)
                    || nextVw != this.vw
                    || nextVh != this.vh
                    || Double.compare(nextDpr, this.dpr) != 0
                    || nextCols != this.cols
                    || nextWs != this.workspaceId
                    || nextVisibleReported != this.visibleReported
                    || !nextVisible.equals(this.visibleWinIds)
                    || nextPin != this.pinWinId;
                this.mode = nextMode;
                this.vw = nextVw;
                this.vh = nextVh;
                this.dpr = nextDpr;
                this.cols = nextCols;
                this.workspaceId = nextWs;
                this.visibleReported = nextVisibleReported;
                this.visibleWinIds = nextVisible;
                this.pinWinId = nextPin;
            }
            if (changed) touchInteract();
            return changed;
        }

        CastAtlasLogic.ClientView snapshotView() {
            synchronized (viewLock) {
                return new CastAtlasLogic.ClientView(
                    viewKey, mode, vw, vh, dpr, cols, visibleWinIds, lastInteractSeq,
                    workspaceId, visibleReported);
            }
        }

        void startWriter() {
            writerThread = new Thread(this::writeLoop, "Cast-Writer");
            writerThread.setDaemon(true);
            writerThread.start();
        }

        boolean isWriteStalled(long nowNs) {
            long start = writeStartNs;
            return start > 0L && (nowNs - start) > STALL_DISCONNECT_NS;
        }

        void closeNow() {
            alive = false;
            queue.close();
            try { sock.close(); } catch (IOException ignored) {}
        }

        private void writeLoop() {
            try {
                while (running && alive) {
                    CastProtocolLogic.OutboundFrame f = queue.pollWait(500L);
                    if (f == null) {
                        if (queue.isClosed()) break;
                        continue;
                    }
                    long t0 = System.nanoTime();
                    writeStartNs = t0;
                    byte[] wsHdr = CastProtocolLogic.encodeWsFrameHeader(f.wsFirstByte, f.totalPayloadLen());
                    out.write(wsHdr);
                    if (f.header != null && f.header.length > 0) out.write(f.header);
                    if (f.payload != null && f.payload.length > 0) out.write(f.payload);
                    out.flush();
                    long dt = System.nanoTime() - t0;
                    writeStartNs = 0L;
                    if (f.closeAfter) break;
                    if (dt > SLOW_WRITE_NS && queue.onSlowWrite()) {
                        requestSyncAndResubmitAsync();
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
            } finally {
                writeStartNs = 0L;
                closeNow();
            }
        }
    }

    /* ======================== PUBLIC STATIC API ======================== */

    public static void addStatusListener(Runnable listener) {
        if (listener != null) STATUS_LISTENERS.addIfAbsent(listener);
    }

    public static void removeStatusListener(Runnable listener) {
        if (listener != null) STATUS_LISTENERS.remove(listener);
    }

    private static void notifyStatusListeners() {
        WaylandServer.MAIN.post(() -> {
            for (Runnable r : STATUS_LISTENERS) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        });
    }

    public static boolean start(Context ctx) {
        if (ctx == null) return false;
        return start(ctx, PrefsStore.isCastAllowLanHttp(ctx));
    }

    public static boolean start(Context ctx, boolean allowLanHttp) {
        if (ctx == null) return false;
        stop();
        if (!WaylandServer.isRunning()) {
            logWarn("Cannot start Aquicast: WaylandServer is not running");
            return false;
        }
        ServerSocket ss = null;
        try {
            ss = bindServer(DEFAULT_PORT, allowLanHttp);
            CastServer srv = new CastServer(ctx.getApplicationContext(), ss, allowLanHttp);
            synchronized (INST_LOCK) {
                active = srv;
            }
            WaylandServer.addWindowListener(srv.winListener);
            WaylandClipboardBridge.setCastClipboardListener(srv::onGuestClipboardText);
            WaylandClipboardBridge.setCastImageClipboardListener(srv::onGuestClipboardImage);
            srv.acceptThread.start();
            String bindAddr = allowLanHttp ? "0.0.0.0" : "127.0.0.1";
            String lanUrl = allowLanHttp ? srv.buildLanUrl() : null;
            logInfo("Aquicast listening on " + bindAddr + ":" + srv.boundPort
                + " (hevc=" + srv.hevcSupported
                + (allowLanHttp ? ", lan_http=true" : "") + ")"
                + (lanUrl != null ? " lan_url=" + lanUrl : ""));
            notifyStatusListeners();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start Aquicast", t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast",
                "Failed to start Aquicast: " + t.getMessage());
            if (ss != null) { try { ss.close(); } catch (IOException ignored) {} }
            notifyStatusListeners();
            return false;
        }
    }

    public static void stop() {
        CastServer prev;
        synchronized (INST_LOCK) {
            prev = active;
            active = null;
        }
        if (prev != null) {
            prev.close();
            notifyStatusListeners();
        }
    }

    public static boolean isRunning() {
        CastServer cur = active;
        return cur != null && cur.running;
    }

    public static boolean isPausedByDesktop() {
        CastServer cur = active;
        return cur != null && cur.running && cur.pausedByDesktop;
    }

    public static void pauseVideoStreamForLocalDesktop() {
        CastServer cur = active;
        if (cur != null) cur.pauseVideoStreamForLocalDesktopInternal(true);
    }

    public static void resumeVideoStreamFromLocalDesktop() {
        CastServer cur = active;
        if (cur != null) cur.resumeVideoStreamFromLocalDesktopInternal(0L);
    }

    public static int activePort() {
        CastServer cur = active;
        return (cur != null && cur.running) ? cur.boundPort : 0;
    }

    public static int connectedClientCount() {
        CastServer cur = active;
        if (cur == null || !cur.running) return 0;
        int count = 0;
        for (ClientSession s : cur.sessionSnapshot) {
            if (s.alive && s.registered) count++;
        }
        return count;
    }

    public static boolean isClientConnected() {
        return connectedClientCount() > 0;
    }

    public static String connectedPeerAddress() {
        CastServer cur = active;
        if (cur == null || !cur.running) return "";
        String firstPeer = "";
        for (ClientSession s : cur.sessionSnapshot) {
            if (!s.alive || !s.registered) continue;
            if (!s.peerIp.isEmpty() && !CastProtocolLogic.isLoopbackAddress(s.peerIp)) {
                return s.peerIp;
            }
            if (firstPeer.isEmpty() && !s.peerIp.isEmpty()) {
                firstPeer = s.peerIp;
            }
        }
        return firstPeer;
    }

    public static boolean isRemoteClientConnected() {
        CastServer cur = active;
        if (cur == null || !cur.running) return false;
        for (ClientSession s : cur.sessionSnapshot) {
            if (s.alive && s.registered && !s.peerIp.isEmpty()
                    && !CastProtocolLogic.isLoopbackAddress(s.peerIp)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Records the currently focused cast window as the logical parent for an imminent
     * {@code PortalFileChooser} native dialog ({@code zenity}/{@code kdialog}).
     */
    public static void recordPendingChooserParent(String instanceId) {
        CastServer cur = active;
        if (cur == null || !cur.running || !isClientConnected()) return;
        int focus;
        synchronized (cur.inputLock) {
            focus = cur.focusedWinId;
        }
        if (focus <= 0) return;
        String inst = instanceId != null ? instanceId.trim() : "";
        String focusInst = cur.resolveInstanceIdForCastWindow(focus);
        if (!inst.isEmpty() && !focusInst.isEmpty() && !inst.equals(focusInst)) {
            return;
        }
        Set<Integer> existingIds = cur.snapshotExistingWinIdsForLaunch();
        long nowMs = SystemClock.uptimeMillis();
        synchronized (cur.chooserParentLock) {
            cur.pendingChooserParentWinId = focus;
            cur.pendingChooserInstId = inst;
            cur.pendingChooserAtMs = nowMs;
            cur.pendingChooserExistingWinIds = existingIds;
        }
    }

    /** Returns current session window capacity (64 in viewport/Mode 3 or multi-client fan-out, 4 in legacy v1.0). */
    public static int maxWindowCapacity() {
        CastServer cur = active;
        if (cur == null || !cur.running) return CastAtlasLogic.MAX_WINDOWS;
        if (connectedClientCount() <= 0) return CastAtlasLogic.MAX_WINDOWS;
        return cur.viewportActive ? CastAtlasLogic.MAX_STREAM_WINDOWS : CastAtlasLogic.MAX_WINDOWS;
    }

    /** True when at least one client is actively connected and the total open window count fits the session cap. */
    public static boolean canAcceptWindowCount(int totalWindowCount) {
        return isClientConnected() && totalWindowCount > 0 && totalWindowCount <= maxWindowCapacity();
    }

    public static int activeWindowCount() {
        CastServer cur = active;
        if (cur == null || !cur.running) return 0;
        CastAtlasLogic.AtlasLayout lay = cur.curLayout;
        return lay != null ? lay.tiles.size() : 0;
    }

    public static void onSettingsChanged() {
        CastServer cur = active;
        if (cur != null && cur.running) {
            for (ClientSession s : cur.sessionSnapshot) {
                if (!s.alive || !s.registered) continue;
                cur.isLauncherAllowed(s);
                try {
                    cur.ctrlExec.execute(() -> cur.sendAppListOnCtrl(s));
                } catch (Throwable ignored) {}
            }
            cur.refreshCachedLanIpAsync();
            WaylandServer.MAIN.post(cur::dispatchWindowReconcileFromMain);
        }
    }

    public static String launchUrl() {
        CastServer cur = active;
        if (cur == null || !cur.running) return "";
        return "http://127.0.0.1:" + cur.boundPort + "/#token=" + cur.token;
    }

    public static boolean isLanHttpActive() {
        CastServer cur = active;
        return cur != null && cur.running && cur.lanHttpActive;
    }

    /** UI-thread-safe cached LAN IPv4 (or empty string when unavailable or LAN mode is off). */
    public static String cachedLanIp() {
        CastServer cur = active;
        if (cur == null || !cur.running || !cur.lanHttpActive) return "";
        String ip = cur.cachedLanIp;
        return ip != null ? ip : "";
    }

    public static String lanLaunchUrl() {
        CastServer cur = active;
        return (cur != null && cur.running && cur.lanHttpActive) ? cur.buildLanUrl() : null;
    }

    public static String statusSummary() {
        CastServer cur = active;
        if (cur == null || !cur.running) return "Idle";
        String lanIp = cur.cachedLanIp;
        String bindHost = cur.lanHttpActive
            ? (lanIp != null && !lanIp.isEmpty() ? lanIp : "0.0.0.0")
            : "127.0.0.1";
        String bind = bindHost + ":" + cur.boundPort;
        int count = 0;
        ClientSession first = null;
        for (ClientSession s : cur.sessionSnapshot) {
            if (s.alive && s.registered) {
                if (first == null) first = s;
                count++;
            }
        }
        if (count == 0 || first == null) {
            return bind + " · Waiting for client";
        }
        CastAtlasLogic.AtlasLayout lay = cur.curLayout;
        int wins = lay != null ? lay.tiles.size() : 0;
        String res = (lay != null && lay.hasVisibleTiles()) ? (lay.canvasW + "x" + lay.canvasH) : "idle";
        double latMs = cur.lastEncLatUs / 1000.0;
        String profile = cur.curProfile != null ? cur.curProfile : first.initialProfile;
        if (count > 1) {
            return String.format(Locale.US, "%s · %d clients · %s · %s · %d win · %.1f ms",
                bind, count, profile, res, wins, latMs);
        }
        String peerTag = (!first.peerIp.isEmpty() && !CastProtocolLogic.isLoopbackAddress(first.peerIp))
            ? (" · " + first.peerIp) : "";
        return String.format(Locale.US, "%s%s · %s · %s · %d win · %.1f ms",
            bind, peerTag, profile, res, wins, latMs);
    }

    /* ======================== INSTANCE LIFECYCLE ======================== */

    private CastServer(Context appCtx, ServerSocket server, boolean lanHttpActive) {
        this.appCtx = appCtx;
        this.server = server;
        this.boundPort = server.getLocalPort();
        this.lanHttpActive = lanHttpActive;
        this.cachedLanIp = lanHttpActive ? detectBestLanIpv4() : null;
        this.token = generateHex(16);
        this.avcProbe = probeHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_AVC);
        this.hevcProbe = probeHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC);
        this.hevcSupported = this.hevcProbe.hwSupported;
        this.ctrlExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(() -> {
                ctrlThread = Thread.currentThread();
                r.run();
            }, "Cast-Ctrl");
            t.setDaemon(true);
            return t;
        });
        this.acceptThread = new Thread(this::acceptLoop, "Cast-Accept");
        this.acceptThread.setDaemon(true);
    }

    private void close() {
        if (!closed.compareAndSet(false, true)) return;
        running = false;
        WaylandServer.removeWindowListener(winListener);
        WaylandClipboardBridge.setCastClipboardListener(null);
        WaylandClipboardBridge.setCastImageClipboardListener(null);
        WaylandServer.MAIN.removeCallbacks(applyResizesOnMain);
        WaylandServer.MAIN.removeCallbacks(dropExpiryTickOnMain);
        cancelDelayedSyncTask();
        try { server.close(); } catch (IOException ignored) {}
        for (Socket s : activeHttpSockets) {
            try { s.close(); } catch (IOException ignored) {}
        }
        activeHttpSockets.clear();
        synchronized (clipLock) {
            latestGuestClipImg = null;
        }
        synchronized (dropLock) {
            nextDropExpiryAtMs = 0L;
        }
        cleanupPendingDropBatches(true);

        List<ClientSession> toClose;
        synchronized (clientLock) {
            toClose = new ArrayList<>(sessions);
            for (ClientSession s : sessions) s.registered = false;
            sessions.clear();
            sessionSnapshot = EMPTY_SESSIONS;
        }
        for (ClientSession s : toClose) {
            s.closeNow();
        }

        clearChooserParentState();
        clearWorkspaceState();
        releaseAllPressedKeys();
        List<Integer> toRestore;
        long leaseToRelease;
        long suspLeaseToRelease;
        synchronized (encoderLock) {
            cancelViewportReopenTimerLocked();
            toRestore = new ArrayList<>(streamingWinIds);
            closeEncoderLocked();
            leaseToRelease = arbiterLeaseId;
            suspLeaseToRelease = suspendedArbiterLeaseId;
            arbiterLeaseId = 0L;
            suspendedArbiterLeaseId = 0L;
            pausedByDesktop = false;
            streamingWinIds.clear();
            curLayout = null;
            viewportActive = false;
            atlasPlanner.reset();
        }
        releaseArbiterLeasesOutsideLock(leaseToRelease, suspLeaseToRelease);
        WaylandWindowRegistry.clearStreamingWindows();
        WaylandWindowRegistry.reattachLocalWindows(toRestore);
        ctrlExec.shutdownNow();
        logInfo("Aquicast stopped (encoded=" + encodedFrames.get() + ")");
    }

    /* ======================== ACCEPT & HTTP / WS HANDSHAKE ======================== */

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = server.accept();
                if (!tryAcquireSlot(activeClientConns, MAX_CLIENT_CONNS)) {
                    try { sock.close(); } catch (IOException ignored) {}
                    continue;
                }
                try {
                    sock.setTcpNoDelay(true);
                    try { sock.setSendBufferSize(SO_SNDBUF_BYTES); } catch (IOException ignored) {}
                    Thread t = new Thread(() -> {
                        try {
                            handleClient(sock);
                        } finally {
                            activeClientConns.decrementAndGet();
                        }
                    }, "Cast-Client");
                    t.setDaemon(true);
                    t.start();
                } catch (Throwable err) {
                    activeClientConns.decrementAndGet();
                    try { sock.close(); } catch (IOException ignored) {}
                }
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket sock) {
        ClientSession session = null;
        activeHttpSockets.add(sock);
        if (!running) {
            activeHttpSockets.remove(sock);
            try { sock.close(); } catch (IOException ignored) {}
            return;
        }
        try {
            long headerDeadlineNs = System.nanoTime() + CastProtocolLogic.HEADER_PHASE_TIMEOUT_MS * 1_000_000L;
            int[] remainingHeaderBytes = new int[]{CastProtocolLogic.MAX_HTTP_HEADER_BLOCK_BYTES};
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String reqLine;
            try {
                reqLine = readHttpLine(sock, in, remainingHeaderBytes, headerDeadlineNs);
            } catch (BadHttpHeaderException bad) {
                sendHttp(out, 400, "text/plain", "bad request".getBytes(StandardCharsets.UTF_8), false);
                return;
            } catch (SocketTimeoutException timeout) {
                sendHttp(out, 408, "text/plain", "request timeout".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            if (reqLine == null) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                sendHttp(out, 400, "text/plain", "bad request".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            String method = parts[0];
            String rawTarget = parts[1];
            int q = rawTarget.indexOf('?');
            String path = q >= 0 ? rawTarget.substring(0, q) : rawTarget;
            String query = q >= 0 ? rawTarget.substring(q + 1) : "";
            boolean isSideChannelPath = "/drop".equals(path) || "/clip/image".equals(path);

            Map<String, String> headers = new HashMap<>();
            boolean duplicateOrigin = false;
            boolean duplicateHost = false;
            boolean duplicateAuth = false;
            boolean duplicateContentLength = false;
            boolean sawEndOfHeaders = false;
            int headerCount = 0;
            String line;
            try {
                while ((line = readHttpLine(sock, in, remainingHeaderBytes, headerDeadlineNs)) != null) {
                    if (line.isEmpty()) {
                        sawEndOfHeaders = true;
                        break;
                    }
                    if (++headerCount > MAX_HTTP_HEADERS) {
                        sendHeaderError(out, isSideChannelPath, 400, "too_many_headers");
                        return;
                    }
                    int c = line.indexOf(':');
                    if (c <= 0) {
                        sendHeaderError(out, isSideChannelPath, 400, "malformed_header");
                        return;
                    }
                    String rawName = line.substring(0, c);
                    if (!CastProtocolLogic.isValidHttpHeaderName(rawName)) {
                        sendHeaderError(out, isSideChannelPath, 400, "malformed_header");
                        return;
                    }
                    String k = rawName.toLowerCase(Locale.ROOT);
                    String v = line.substring(c + 1).trim();
                    if (headers.containsKey(k)) {
                        if ("origin".equals(k)) duplicateOrigin = true;
                        else if ("host".equals(k)) duplicateHost = true;
                        else if ("authorization".equals(k)) duplicateAuth = true;
                        else if ("content-length".equals(k)) duplicateContentLength = true;
                    }
                    headers.put(k, v);
                }
            } catch (BadHttpHeaderException bad) {
                sendHeaderError(out, isSideChannelPath, 400, "malformed_header");
                return;
            } catch (SocketTimeoutException timeout) {
                sendHeaderError(out, isSideChannelPath, 408, "timeout");
                return;
            }
            if (!sawEndOfHeaders) return;

            if ("/".equals(path) || "/index.html".equals(path)) {
                if (!"GET".equals(method)) {
                    sendHttp(out, 405, "text/plain", "method not allowed".getBytes(StandardCharsets.UTF_8), false, "GET");
                    return;
                }
                serveViewerHtml(out);
                return;
            }
            if ("/drop".equals(path)) {
                handleHttpDrop(sock, in, out, method, headers,
                    duplicateOrigin, duplicateHost, duplicateAuth, duplicateContentLength);
                return;
            }
            if ("/clip/image".equals(path)) {
                handleHttpClipImage(sock, in, out, method, query, headers,
                    duplicateOrigin, duplicateHost, duplicateAuth, duplicateContentLength);
                return;
            }
            if (!"/ws".equals(path)) {
                sendHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), false);
                return;
            }

            boolean allowProxy = PrefsStore.isCastAllowRemoteProxy(appCtx);
            if (duplicateOrigin || duplicateHost || !CastProtocolLogic.isAllowedCastWsOrigin(
                    headers.get("origin"), headers.get("host"), allowProxy, lanHttpActive)) {
                sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            String wsKey = headers.get("sec-websocket-key");
            if (wsKey == null || wsKey.isEmpty()) {
                sendHttp(out, 400, "text/plain", "bad request".getBytes(StandardCharsets.UTF_8), false);
                return;
            }

            String upgradeResp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + CastProtocolLogic.computeWsAccept(wsKey) + "\r\n\r\n";
            out.write(upgradeResp.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            /* Authenticate via client_hello within AUTH_TIMEOUT_MS BEFORE touching any active session. */
            sock.setSoTimeout(CastProtocolLogic.AUTH_TIMEOUT_MS);
            WsFrame first;
            try {
                first = readWsFrame(in, CastProtocolLogic.MAX_CONTROL_BYTES);
            } catch (SocketTimeoutException timeout) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_AUTH, "auth_timeout");
                return;
            }
            if (first == null) return;
            if (!first.fin) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_PROTOCOL, "fragmented_frame");
                return;
            }
            if (first.opcode != 0x1) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_PROTOCOL, "expected_text");
                return;
            }
            String helloText = new String(first.payload, StandardCharsets.UTF_8);
            CastProtocolLogic.ControlMessage hello = CastProtocolLogic.parseMessage(helloText);
            if (hello == null || !"client_hello".equals(hello.t)) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_AUTH, "expected_client_hello");
                return;
            }
            if (hello.v != CastProtocolLogic.PROTOCOL_VERSION) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_PROTOCOL, "unsupported_version");
                return;
            }
            if (!CastProtocolLogic.constantTimeEquals(token, hello.auth)) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_AUTH, "invalid_auth");
                return;
            }
            List<String> clientProfiles = hello.profiles != null
                ? Collections.unmodifiableList(new ArrayList<>(hello.profiles))
                : Collections.emptyList();
            String codecPref = PrefsStore.getCastCodec(appCtx);
            String singleProfile = CastProtocolLogic.negotiateProfile(clientProfiles, hevcSupported, codecPref);
            if (singleProfile == null || !clientProfiles.contains(CastProtocolLogic.PROFILE_ATLAS_H264)) {
                writeDirectErrorAndClose(out, CastProtocolLogic.ERR_PROTOCOL, "unsupported_profile");
                return;
            }

            /* Auth succeeded: admit session under clientLock (legacy 4003 supersede, same-clientId 4003 replace, or 4004 cap). */
            String cid = CastProtocolLogic.normalizeClientId(hello.clientId);
            String mode = CastProtocolLogic.normalizeClientMode(hello.mode);
            int pinWinId = Math.max(0, hello.pinWinId);
            String peerIp = extractPeerIp(sock);
            boolean launcherAllowed = CastProtocolLogic.isLauncherAllowedForSession(
                lanHttpActive, peerIp, PrefsStore.isCastAllowLanLauncher(appCtx));
            long seq = sessionSeqGen.getAndIncrement();

            List<ClientSession> supersededList = new ArrayList<>();
            int rejectCode = 0;
            String rejectMsg = null;
            String serverHelloProfile = singleProfile;
            synchronized (clientLock) {
                if (!running) {
                    rejectCode = CastProtocolLogic.ERR_PROTOCOL;
                    rejectMsg = "server_stopping";
                } else {
                    if (cid.isEmpty()) {
                        for (ClientSession existing : sessions) {
                            existing.registered = false;
                            supersededList.add(existing);
                        }
                        sessions.clear();
                    } else {
                        for (Iterator<ClientSession> it = sessions.iterator(); it.hasNext(); ) {
                            ClientSession existing = it.next();
                            if (cid.equals(existing.clientId)) {
                                existing.registered = false;
                                supersededList.add(existing);
                                it.remove();
                            }
                        }
                        if (sessions.size() >= CastProtocolLogic.MAX_FANOUT_CLIENTS) {
                            rejectCode = CastProtocolLogic.ERR_MAX_CLIENTS;
                            rejectMsg = "max_clients";
                        }
                    }
                    if (rejectCode == 0) {
                        int assignedWs;
                        if (cid.isEmpty()) {
                            assignedWs = CastProtocolLogic.DEFAULT_WORKSPACE;
                        } else if (hello.hasWs) {
                            assignedWs = CastProtocolLogic.normalizeWorkspaceId(hello.ws);
                        } else if (!supersededList.isEmpty()) {
                            assignedWs = CastProtocolLogic.normalizeWorkspaceId(
                                supersededList.get(0).getWorkspaceId());
                        } else {
                            List<Integer> peerWorkspaces = new ArrayList<>(sessions.size());
                            for (ClientSession existing : sessions) {
                                if (existing.alive) peerWorkspaces.add(existing.getWorkspaceId());
                            }
                            assignedWs = CastAtlasLogic.pickAutoWorkspace(peerWorkspaces);
                        }
                        List<List<String>> allProfiles = new ArrayList<>(sessions.size() + 1);
                        for (ClientSession existing : sessions) {
                            if (existing.alive) allProfiles.add(existing.supportedProfiles);
                        }
                        allProfiles.add(clientProfiles);
                        String shared = CastProtocolLogic.negotiateSharedProfile(
                            allProfiles, hevcSupported, codecPref);
                        if (shared == null) shared = CastProtocolLogic.PROFILE_ATLAS_H264;
                        String runningProfile = curProfile;
                        if (CastProtocolLogic.PROFILE_ATLAS_H264.equals(runningProfile)
                                && CastProtocolLogic.PROFILE_ATLAS_HEVC.equals(shared)) {
                            serverHelloProfile = CastProtocolLogic.PROFILE_ATLAS_H264;
                        } else {
                            serverHelloProfile = shared;
                        }
                        session = new ClientSession(sock, out, cid, seq, clientProfiles, serverHelloProfile,
                            peerIp, launcherAllowed, mode, hello.vw, hello.vh, hello.dpr, pinWinId, assignedWs);
                        session.registered = true;
                        sessions.add(session);
                        refreshSessionSnapshotLocked();
                    }
                }
            }
            if (rejectCode != 0) {
                writeDirectErrorAndClose(out, rejectCode, rejectMsg);
                return;
            }
            activeHttpSockets.remove(sock);
            for (ClientSession superseded : supersededList) {
                onSessionDisconnectedInputCleanup(superseded);
                superseded.queue.offerText(CastProtocolLogic.buildErrorJson(
                    CastProtocolLogic.ERR_SUPERSEDED, "superseded"));
                superseded.queue.offerClose(CastProtocolLogic.ERR_SUPERSEDED, "superseded");
                superseded.queue.close();
            }

            session.queue.markWaitingForKey();
            session.startWriter();
            session.queue.offerText(CastProtocolLogic.buildServerHelloJson(
                serverHelloProfile, CastProtocolLogic.buildFeatures(true), session.getWorkspaceId()));

            final ClientSession authSession = session;
            final CastProtocolLogic.ControlMessage authHello = hello;
            WaylandServer.MAIN.post(() -> {
                if (!isSessionActive(authSession)) return;
                List<CastAtlasLogic.WindowSpec> initialWins = snapshotWindowsOnMain();
                try {
                    ctrlExec.execute(() -> {
                        activateSessionEncoder(authSession, authHello, initialWins);
                        notifyStatusListeners();
                    });
                } catch (Throwable ignored) {}
            });
            logInfo("Client authenticated (peer=" + (peerIp.isEmpty() ? "unknown" : peerIp)
                + ", cid=" + (cid.isEmpty() ? "legacy" : cid)
                + ", mode=" + mode
                + ", ws=" + session.getWorkspaceId()
                + ", profile=" + serverHelloProfile
                + ", clients=" + connectedClientCount()
                + (hello.vw > 0 && hello.vh > 0 ? (", vp=" + hello.vw + "x" + hello.vh + "@" + hello.dpr) : "")
                + ")");
            refreshCachedLanIpAsync();
            notifyStatusListeners();

            wsReadLoop(session, in);
        } catch (Throwable ignored) {
        } finally {
            activeHttpSockets.remove(sock);
            if (session != null) {
                session.closeNow();
                boolean removed;
                boolean allGone;
                synchronized (clientLock) {
                    removed = removeSessionLocked(session);
                    allGone = sessions.isEmpty();
                }
                onSessionDisconnectedInputCleanup(session);
                if (removed) {
                    if (allGone) {
                        onAllClientsDisconnected();
                    } else {
                        WaylandServer.MAIN.post(this::dispatchWindowReconcileFromMain);
                    }
                    notifyStatusListeners();
                }
            } else {
                try { sock.close(); } catch (IOException ignored2) {}
            }
        }
    }

    private void wsReadLoop(ClientSession session, InputStream in) throws IOException {
        session.sock.setSoTimeout(1000);
        while (running && session.alive) {
            WsFrame frame;
            try {
                frame = readWsFrame(in, CastProtocolLogic.MAX_CLIPBOARD_BYTES);
            } catch (SocketTimeoutException tick) {
                long nowNs = System.nanoTime();
                long nowMs = SystemClock.uptimeMillis();
                if (session.isWriteStalled(nowNs)) {
                    logWarn("CastWriter stalled >3s; disconnecting client");
                    break;
                }
                if (nowMs - session.lastRxMs > CastProtocolLogic.PING_TIMEOUT_MS) {
                    logWarn("Client keepalive timeout; disconnecting");
                    break;
                }
                if (nowMs - session.lastPingTxMs >= CastProtocolLogic.PING_INTERVAL_MS) {
                    session.lastPingTxMs = nowMs;
                    session.queue.offerText(CastProtocolLogic.buildPingJson(System.currentTimeMillis()));
                }
                continue;
            }
            if (frame == null) break;
            session.lastRxMs = SystemClock.uptimeMillis();
            if (!frame.fin) {
                session.queue.offerText(CastProtocolLogic.buildErrorJson(
                    CastProtocolLogic.ERR_PROTOCOL, "fragmented_frame"));
                session.queue.offerClose(CastProtocolLogic.ERR_PROTOCOL, "fragmented_frame");
                break;
            }
            if (frame.opcode == 0x8) break;
            if (frame.opcode == 0x9) {
                session.queue.offerWsPong(frame.payload);
                continue;
            }
            if (frame.opcode == 0xA) continue;
            if (frame.opcode == 0x1 && frame.payload.length > 0) {
                String json = new String(frame.payload, StandardCharsets.UTF_8);
                CastProtocolLogic.ControlMessage msg = CastProtocolLogic.parseMessage(json);
                if (msg == null) continue;
                if (frame.payload.length > CastProtocolLogic.MAX_CONTROL_BYTES && !"clipboard".equals(msg.t)) {
                    session.queue.offerText(CastProtocolLogic.buildErrorJson(
                        CastProtocolLogic.ERR_PROTOCOL, "frame_too_large"));
                    session.queue.offerClose(CastProtocolLogic.ERR_PROTOCOL, "frame_too_large");
                    break;
                }
                handleClientMessage(session, msg);
            }
        }
    }

    private void refreshSessionSnapshotLocked() {
        sessionSnapshot = sessions.isEmpty()
            ? EMPTY_SESSIONS
            : sessions.toArray(new ClientSession[0]);
    }

    private boolean removeSessionLocked(ClientSession session) {
        if (session == null) return false;
        session.registered = false;
        boolean removed = sessions.remove(session);
        if (removed) refreshSessionSnapshotLocked();
        return removed;
    }

    private static boolean hasAnyLiveSessionIn(ClientSession[] snap) {
        if (snap == null) return false;
        for (ClientSession s : snap) {
            if (s.alive && s.registered) return true;
        }
        return false;
    }

    private boolean hasAnyLiveSession() {
        return hasAnyLiveSessionIn(sessionSnapshot);
    }

    private List<ClientSession> snapshotLiveSessions() {
        ClientSession[] snap = sessionSnapshot;
        if (snap.length == 0) return Collections.emptyList();
        List<ClientSession> out = new ArrayList<>(snap.length);
        for (ClientSession s : snap) {
            if (s.alive && s.registered) out.add(s);
        }
        return out;
    }

    private List<ClientSession> snapshotActivatedSessions() {
        ClientSession[] snap = sessionSnapshot;
        if (snap.length == 0) return Collections.emptyList();
        List<ClientSession> out = new ArrayList<>(snap.length);
        for (ClientSession s : snap) {
            if (s.alive && s.registered && s.activated) out.add(s);
        }
        return out;
    }

    private List<CastAtlasLogic.ClientView> snapshotClientViews(List<ClientSession> list) {
        if (list == null || list.isEmpty()) return Collections.emptyList();
        List<CastAtlasLogic.ClientView> views = new ArrayList<>(list.size());
        for (ClientSession s : list) {
            views.add(s.snapshotView());
        }
        return views;
    }

    /* ======================== CONTROL MESSAGE DISPATCH ======================== */

    private void handleClientMessage(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        if (!isSessionActive(session)) return;
        switch (msg.t) {
            case "ping": {
                long submitted = WaylandServer.streamSubmittedCountToken(sinkOwnerToken);
                CastProtocolLogic.Stats stats = new CastProtocolLogic.Stats(
                    submitted, encodedFrames.get(), session.queue.droppedFrames(), lastEncLatUs);
                session.queue.offerText(CastProtocolLogic.buildPongJson(
                    msg.t0, System.nanoTime() / 1000L, stats));
                break;
            }
            case "pong":
                break;
            case "keyframe_req": {
                long nowMs = SystemClock.uptimeMillis();
                long prev = session.lastKeyframeReqMs;
                if (prev <= 0L || nowMs < prev
                        || (nowMs - prev) >= CastProtocolLogic.KEYFRAME_REQ_MIN_INTERVAL_MS) {
                    session.lastKeyframeReqMs = nowMs;
                    requestSyncAndResubmitAsync(session);
                }
                break;
            }
            case "win_ctrl":
                handleWinCtrl(session, msg);
                break;
            case "pointer":
                handlePointer(session, msg);
                break;
            case "wheel":
                handleWheel(session, msg);
                break;
            case "key":
                handleKey(session, msg);
                break;
            case "ime":
                handleIme(session, msg);
                break;
            case "clipboard":
                handleClientClipboard(msg.text);
                break;
            case "viewport":
                handleViewport(session, msg);
                break;
            case "app_list_req":
                handleAppListReq(session);
                break;
            case "app_launch":
                handleAppLaunch(session, msg);
                break;
            default:
                break;
        }
    }

    private void handleWinCtrl(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        int winId = msg.winId;
        if (winId <= 0) return;
        switch (msg.op) {
            case "resize": {
                List<CastAtlasLogic.ClientView> views = snapshotClientViews(snapshotLiveSessions());
                if (!CastAtlasLogic.isResizeOwner(session.viewKey, winId, views)) {
                    break;
                }
                synchronized (resizeLock) {
                    pendingResizes.put(winId, new PendingResize(session.viewKey, msg.w, msg.h, msg.scale));
                }
                WaylandServer.MAIN.removeCallbacks(applyResizesOnMain);
                WaylandServer.MAIN.postDelayed(applyResizesOnMain, CastAtlasLogic.RESIZE_DEBOUNCE_MS);
                break;
            }
            case "focus": {
                PreemptedLock[] preempted = new PreemptedLock[1];
                boolean accepted = false;
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (msg.focused) {
                        focusWindowForSessionLocked(session, winId, preempted);
                        accepted = true;
                    } else {
                        if (lockedSession == session && lockedPtrWinId == winId) {
                            int prevLocked = lockedPtrWinId;
                            lockedSession = null;
                            lockedPtrWinId = 0;
                            WaylandServer.setStreamPointerLock(prevLocked, false);
                        }
                        releaseSessionWindowPressedKeysLocked(session, winId);
                        if ((focusedSession == session || focusedSession == null) && focusedWinId == winId) {
                            WaylandServer.setFocus(winId, false);
                            focusedSession = null;
                            focusedWinId = 0;
                            lastKeyMods = 0;
                        }
                    }
                }
                notifyPreemptedLock(preempted[0]);
                if (accepted) {
                    session.touchInteract();
                    maybeRefreshWantPtrLockForSession(session, winId);
                    maybePromoteCulledWindow(winId);
                }
                break;
            }
            case "ptr_lock": {
                boolean lock = Boolean.TRUE.equals(msg.ptrLocked);
                PreemptedLock[] preempted = new PreemptedLock[1];
                boolean accepted = false;
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    lastWheelWinId = 0;
                    lastWheelPx = Float.NaN;
                    lastWheelPy = Float.NaN;
                    if (lock) {
                        if (lockedPtrWinId > 0 && (lockedSession != session || lockedPtrWinId != winId)) {
                            ClientSession prevLockSess = lockedSession;
                            int prevLocked = lockedPtrWinId;
                            lockedSession = null;
                            lockedPtrWinId = 0;
                            WaylandServer.setStreamPointerLock(prevLocked, false);
                            if (prevLockSess != null && prevLockSess != session) {
                                preempted[0] = new PreemptedLock(prevLockSess, prevLocked);
                            }
                        }
                        if (focusedSession != session || focusedWinId != winId) {
                            focusWindowForSessionLocked(session, winId, preempted[0] == null ? preempted : null);
                        }
                        lockedSession = session;
                        lockedPtrWinId = winId;
                        WaylandServer.setStreamPointerLock(winId, true);
                        accepted = true;
                    } else {
                        if (lockedSession == session && lockedPtrWinId == winId) {
                            lockedSession = null;
                            lockedPtrWinId = 0;
                            WaylandServer.setStreamPointerLock(winId, false);
                        }
                    }
                }
                if (accepted) session.touchInteract();
                notifyPreemptedLock(preempted[0]);
                break;
            }
            case "close": {
                PreemptedLock preempted = null;
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (lockedPtrWinId == winId) {
                        if (lockedSession != null && lockedSession != session) {
                            preempted = new PreemptedLock(lockedSession, winId);
                        }
                        lockedSession = null;
                        lockedPtrWinId = 0;
                        WaylandServer.setStreamPointerLock(winId, false);
                    }
                    releaseWindowPressedKeysAllSessionsLocked(winId);
                    if (focusedWinId == winId) {
                        focusedSession = null;
                        focusedWinId = 0;
                        lastKeyMods = 0;
                    }
                }
                notifyPreemptedLock(preempted);
                WaylandServer.requestClose(winId);
                break;
            }
            case "move_ws": {
                if (!msg.hasWs) break;
                final int targetWs = CastProtocolLogic.normalizeWorkspaceId(msg.ws);
                WaylandServer.MAIN.post(() -> {
                    if (!isSessionActive(session)) return;
                    List<WaylandServer.WindowSnapshot> raw = WaylandServer.listWindows(null);
                    if (raw == null || raw.isEmpty()) return;
                    List<WaylandServer.WindowSnapshot> eligible = new ArrayList<>(raw.size());
                    Set<Integer> openIds = new HashSet<>(raw.size() * 2);
                    for (int i = 0; i < raw.size(); i++) {
                        WaylandServer.WindowSnapshot w = raw.get(i);
                        if (ExternalDisplayLogic.shouldExcludeWindowFromCast(
                                WaylandWindowRegistry.isExternallyHosted(w.winId))) {
                            continue;
                        }
                        eligible.add(w);
                        openIds.add(w.winId);
                    }
                    if (!openIds.contains(winId)) return;
                    Map<Integer, Integer> parentByWinId = new HashMap<>(eligible.size() * 2);
                    synchronized (chooserParentLock) {
                        for (int i = 0; i < eligible.size(); i++) {
                            WaylandServer.WindowSnapshot w = eligible.get(i);
                            int pId = w.parentWinId;
                            if (pId == 0) {
                                Integer latched = logicalParentByWinId.get(w.winId);
                                if (latched != null && latched > 0 && openIds.contains(latched)) {
                                    pId = latched;
                                }
                            }
                            parentByWinId.put(w.winId, pId);
                        }
                    }
                    Set<Integer> moved = CastAtlasLogic.collectDescendants(winId, parentByWinId);
                    synchronized (workspaceLock) {
                        for (int id : moved) {
                            winWorkspaceByWinId.put(id, targetWs);
                        }
                        explicitlyMovedWinIds.add(winId);
                        for (int id : moved) {
                            if (id != winId) explicitlyMovedWinIds.remove(id);
                        }
                    }
                    PreemptedLock preempted = null;
                    synchronized (inputLock) {
                        if (lockedPtrWinId > 0 && moved.contains(lockedPtrWinId)
                                && lockedSession != null && lockedSession.getWorkspaceId() != targetWs) {
                            ClientSession prevLockSess = lockedSession;
                            int prevLocked = lockedPtrWinId;
                            lockedSession = null;
                            lockedPtrWinId = 0;
                            WaylandServer.setStreamPointerLock(prevLocked, false);
                            preempted = new PreemptedLock(prevLockSess, prevLocked);
                        }
                        if (focusedWinId > 0 && moved.contains(focusedWinId)
                                && focusedSession != null && focusedSession.getWorkspaceId() != targetWs) {
                            int prevFocus = focusedWinId;
                            releaseSessionWindowPressedKeysLocked(focusedSession, prevFocus);
                            WaylandServer.setFocus(prevFocus, false);
                            focusedSession = null;
                            focusedWinId = 0;
                            lastKeyMods = 0;
                        }
                    }
                    notifyPreemptedLock(preempted);
                    dispatchWindowReconcileFromMain();
                });
                break;
            }
            default:
                break;
        }
    }

    private float tileScaleFor(int winId) {
        CastAtlasLogic.AtlasLayout lay = curLayout;
        if (lay != null) {
            CastAtlasLogic.Tile t = lay.findTile(winId);
            if (t != null) return (float) t.scale();
        }
        return 1.0f;
    }

    private int eventTimeMs(long ts) {
        return ts > 0L ? (int) (ts & 0xffffffffL) : (int) (SystemClock.uptimeMillis() & 0xffffffffL);
    }

    private void handlePointer(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        int winId = msg.winId;
        if (winId <= 0) return;
        int ts = eventTimeMs(msg.ts);
        float sc = tileScaleFor(winId);
        float px = (float) (msg.x * sc);
        float py = (float) (msg.y * sc);
        switch (msg.op) {
            case "move":
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (lockedSession != null && lockedSession != session && lockedPtrWinId == winId) {
                        return;
                    }
                }
                WaylandServer.pointer(winId, 0, 0, ts, px, py, 0);
                break;
            case "down": {
                PreemptedLock[] preempted = new PreemptedLock[1];
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (!msg.hasPos) {
                        if (lockedSession != session || lockedPtrWinId != winId) {
                            return;
                        }
                    } else if (focusedWinId <= 0 || focusedSession != session) {
                        focusWindowForSessionLocked(session, winId, preempted);
                    }
                }
                notifyPreemptedLock(preempted[0]);
                session.touchInteract();
                if (msg.hasPos) {
                    maybeRefreshWantPtrLockForSession(session, winId);
                }
                maybePromoteCulledWindow(winId);
                if (!msg.hasPos) {
                    WaylandServer.pointer(winId, 0, 5, ts, 0f, 0f, msg.btn);
                } else {
                    WaylandServer.pointer(winId, 0, 1, ts, px, py, msg.btn);
                }
                break;
            }
            case "up":
                if (!msg.hasPos) {
                    synchronized (inputLock) {
                        if (!isSessionActive(session) || lockedSession != session || lockedPtrWinId != winId) {
                            return;
                        }
                    }
                    WaylandServer.pointer(winId, 0, 6, ts, 0f, 0f, msg.btn);
                } else {
                    if (!isSessionActive(session)) return;
                    WaylandServer.pointer(winId, 0, 2, ts, px, py, msg.btn);
                }
                break;
            case "leave":
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (lockedSession != null && lockedSession != session && lockedPtrWinId == winId) {
                        return;
                    }
                }
                WaylandServer.pointer(winId, 0, 4, ts, 0f, 0f, 0);
                break;
            case "rel":
                synchronized (inputLock) {
                    if (!isSessionActive(session) || lockedSession != session || lockedPtrWinId != winId) {
                        return;
                    }
                }
                WaylandServer.pointerRelative(winId, (float) msg.dx, (float) msg.dy,
                    msg.ts > 0L ? msg.ts * 1000L : System.nanoTime() / 1000L);
                break;
            case "touch_down": {
                PreemptedLock[] preempted = new PreemptedLock[1];
                synchronized (inputLock) {
                    if (!isSessionActive(session)) return;
                    if (focusedWinId <= 0 || focusedSession != session) {
                        focusWindowForSessionLocked(session, winId, preempted);
                    }
                }
                notifyPreemptedLock(preempted[0]);
                session.touchInteract();
                maybePromoteCulledWindow(winId);
                WaylandServer.touch(winId, 0, 0, ts, msg.id, px, py);
                WaylandServer.touch(winId, 0, 3, ts, 0, 0f, 0f);
                break;
            }
            case "touch_move":
                WaylandServer.touch(winId, 0, 1, ts, msg.id, px, py);
                WaylandServer.touch(winId, 0, 3, ts, 0, 0f, 0f);
                break;
            case "touch_up":
                WaylandServer.touch(winId, 0, 2, ts, msg.id, 0f, 0f);
                WaylandServer.touch(winId, 0, 3, ts, 0, 0f, 0f);
                break;
            default:
                break;
        }
    }

    private void handleWheel(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        int winId = msg.winId;
        if (winId <= 0) return;
        int ts = eventTimeMs(msg.ts);
        if (msg.hasPos) {
            float sc = tileScaleFor(winId);
            float px = (float) (msg.x * sc);
            float py = (float) (msg.y * sc);
            synchronized (inputLock) {
                if (!isSessionActive(session)) return;
                if (lockedSession != null && lockedSession != session && lockedPtrWinId == winId) {
                    return;
                }
                boolean isLocked = (lockedPtrWinId == winId);
                if (!isLocked && (lastWheelWinId != winId || px != lastWheelPx || py != lastWheelPy)) {
                    lastWheelWinId = winId;
                    lastWheelPx = px;
                    lastWheelPy = py;
                    WaylandServer.pointer(winId, 0, 0, ts, px, py, 0);
                }
            }
        } else {
            synchronized (inputLock) {
                if (!isSessionActive(session)) return;
                if (lockedSession != null && lockedSession != session && lockedPtrWinId == winId) {
                    return;
                }
            }
        }
        /* wl_jni_input.c kind=3 expects x=vertical(dy), y=horizontal(dx), arg=(discrete?0:1). */
        WaylandServer.pointer(winId, 0, 3, ts, (float) msg.dy, (float) msg.dx, msg.discrete ? 0 : 1);
    }

    private void dispatchKeyLocked(ClientSession session, int winId, int ts, int code,
                                   boolean down, int mods, int locked, boolean queued) {
        PreemptedLock[] preempted = new PreemptedLock[1];
        synchronized (inputLock) {
            if (!isSessionActive(session)) return;
            if (queued) {
                if (down && (focusedSession != session || focusedWinId != winId)) return;
                if (!down && (focusedSession != session || focusedWinId != winId)) {
                    Map<Integer, Set<Integer>> byWin = pressedKeysBySession.get(session);
                    Set<Integer> s = byWin != null ? byWin.get(winId) : null;
                    if (s == null || code <= 0 || !s.contains(code)) return;
                }
            } else if (down && (focusedSession != session || focusedWinId != winId)) {
                focusWindowForSessionLocked(session, winId, preempted);
            }
            if (mods >= 0) lastKeyMods = mods;
            if (locked >= 0) lastKeyLocked = locked;
            if (code > 0) {
                if (down) {
                    pressedKeysBySession
                        .computeIfAbsent(session, k -> new HashMap<>())
                        .computeIfAbsent(winId, k -> new HashSet<>())
                        .add(code);
                } else {
                    Map<Integer, Set<Integer>> byWin = pressedKeysBySession.get(session);
                    Set<Integer> s = byWin != null ? byWin.get(winId) : null;
                    if (s != null) {
                        s.remove(code);
                        if (s.isEmpty()) {
                            byWin.remove(winId);
                            if (byWin.isEmpty()) pressedKeysBySession.remove(session);
                        }
                    }
                    if (isKeyHeldByOtherSessionLocked(session, winId, code)) {
                        return;
                    }
                }
            }
            WaylandServer.key(winId, ts, code, down ? 1 : 0, mods, locked);
        }
        notifyPreemptedLock(preempted[0]);
    }

    private void handleKey(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        int winId = msg.winId;
        if (winId <= 0) return;
        if (msg.down) {
            session.touchInteract();
            maybePromoteCulledWindow(winId);
        }
        int ts = eventTimeMs(msg.ts);
        if (X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(winId)) {
            final int code = msg.code;
            final boolean down = msg.down;
            final int mods = msg.mods;
            final int locked = msg.locked;
            boolean queued = X11ImeBridge.runOrdered(() -> {
                if (!isSessionActive(session)) return;
                dispatchKeyLocked(session, winId, ts, code, down, mods, locked, true);
            });
            if (!queued && !down && code > 0) {
                synchronized (inputLock) {
                    Map<Integer, Set<Integer>> byWin = pressedKeysBySession.get(session);
                    Set<Integer> s = byWin != null ? byWin.get(winId) : null;
                    if (s != null && s.remove(code)) {
                        if (s.isEmpty()) {
                            byWin.remove(winId);
                            if (byWin.isEmpty()) pressedKeysBySession.remove(session);
                        }
                        if (!isKeyHeldByOtherSessionLocked(session, winId, code)) {
                            WaylandServer.key(winId, ts, code, 0, mods, locked);
                        }
                    }
                }
            }
            return;
        }
        dispatchKeyLocked(session, winId, ts, msg.code, msg.down, msg.mods, msg.locked, false);
    }

    private boolean isSessionActive(ClientSession session) {
        return running && session != null && session.alive && session.registered;
    }

    private boolean isSessionFocusedOn(ClientSession session, int winId) {
        if (winId <= 0) return false;
        synchronized (inputLock) {
            return isSessionActive(session) && focusedSession == session && focusedWinId == winId;
        }
    }

    /** Ensures {@code (session, winId)} holds Wayland/X11 focus before IME delivery; returns true if focus changed. */
    private boolean ensureImeFocus(ClientSession session, int winId) {
        PreemptedLock[] preempted = new PreemptedLock[1];
        boolean changed;
        synchronized (inputLock) {
            if (!isSessionActive(session) || winId <= 0) return false;
            if (focusedSession == session && focusedWinId == winId) return false;
            changed = focusWindowForSessionLocked(session, winId, preempted);
        }
        notifyPreemptedLock(preempted[0]);
        return changed;
    }

    private boolean sendSyntheticKey(ClientSession session, int winId, int evdev, boolean shift) {
        if (winId <= 0 || evdev <= 0) return false;
        int ts = (int) (SystemClock.uptimeMillis() & 0xffffffffL);
        synchronized (inputLock) {
            if (!isSessionActive(session) || focusedSession != session || focusedWinId != winId) return false;
            int savedMods = lastKeyMods;
            int savedLocked = lastKeyLocked;
            if (shift) WaylandServer.setVirtualModifiers(winId, ModifierRailLogic.MOD_SHIFT);
            try {
                WaylandServer.key(winId, ts, evdev, 1, 0, 0);
                WaylandServer.key(winId, ts, evdev, 0, 0, 0);
            } finally {
                if (shift) WaylandServer.setVirtualModifiers(winId, 0);
                if (savedMods != 0 || savedLocked != 0) {
                    WaylandServer.key(winId, ts, 0, 0, savedMods, savedLocked);
                }
            }
            return true;
        }
    }

    private void sendX11DeleteKeys(ClientSession session, int winId, int delBefore, int delAfter) {
        for (int i = 0; i < delBefore; i++) {
            if (!sendSyntheticKey(session, winId, 14, false)) return; /* KEY_BACKSPACE */
        }
        for (int i = 0; i < delAfter; i++) {
            if (!sendSyntheticKey(session, winId, 111, false)) return; /* KEY_DELETE */
        }
    }

    private void sendX11AsciiFallback(ClientSession session, int winId, String text) {
        if (winId <= 0 || text == null || text.isEmpty()) return;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') continue;
            int code = ImePolicyLogic.asciiToEvdev(ch);
            if (code != 0) {
                if (!sendSyntheticKey(session, winId, code & 0xFF, (code & 0x100) != 0)) return;
            }
        }
    }

    private void handleIme(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        int winId = msg.winId;
        if (winId <= 0) return;
        boolean isX11 = X11ImeBridge.isX11Window(winId);
        boolean hasActiveTi = isX11 && WaylandServer.hasActiveTextInput(winId);
        List<String> x11Socks = (isX11 && !hasActiveTi)
            ? X11ImeBridge.candidateSocketsForWindow(winId)
            : Collections.emptyList();
        boolean bridgeBusy = isX11 && !hasActiveTi && X11ImeBridge.isBusy();
        CastProtocolLogic.ImePlan plan = CastProtocolLogic.planImeDispatch(
            winId, msg.commit, msg.preedit, msg.delBefore, msg.delAfter,
            isX11, hasActiveTi, !x11Socks.isEmpty(), bridgeBusy);

        if (plan.route == CastProtocolLogic.IME_ROUTE_NONE) return;
        boolean hasTextActivity = plan.hasCommit || !msg.preedit.isEmpty()
            || msg.delBefore > 0 || msg.delAfter > 0;
        if (hasTextActivity) {
            session.touchInteract();
            maybePromoteCulledWindow(winId);
        }

        if (plan.route == CastProtocolLogic.IME_ROUTE_WAYLAND) {
            if (hasTextActivity) {
                ensureImeFocus(session, winId);
            }
            if (!isSessionFocusedOn(session, winId)) return;
            if (!hasTextActivity) maybePromoteCulledWindow(winId);
            byte[] commit = plan.hasCommit ? plan.commitText.getBytes(StandardCharsets.UTF_8) : null;
            byte[] preedit = !msg.preedit.isEmpty() ? msg.preedit.getBytes(StandardCharsets.UTF_8) : null;
            WaylandServer.imeUpdate(winId, Math.max(0, msg.delBefore), Math.max(0, msg.delAfter),
                commit, preedit, Math.max(0, msg.cursor));
            return;
        }

        boolean focusSwitched = ensureImeFocus(session, winId);
        final int db = plan.delBeforeKeys;
        final int da = plan.delAfterKeys;
        final String commitText = plan.commitText;
        if (plan.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE) {
            X11ImeBridge.submit(
                x11Socks, db, da, commitText, focusSwitched,
                () -> isSessionFocusedOn(session, winId),
                () -> {
                    if (!isSessionFocusedOn(session, winId)) return;
                    if (db > 0 || da > 0) sendX11DeleteKeys(session, winId, db, da);
                    if (!commitText.isEmpty()) sendX11AsciiFallback(session, winId, commitText);
                });
        } else {
            X11ImeBridge.runOrdered(() -> {
                if (!isSessionFocusedOn(session, winId)) return;
                if (db > 0 || da > 0) sendX11DeleteKeys(session, winId, db, da);
                if (!commitText.isEmpty()) sendX11AsciiFallback(session, winId, commitText);
            });
        }
    }

    private void handleClientClipboard(String text) {
        if (text == null) return;
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > CastProtocolLogic.MAX_CLIPBOARD_BYTES) return;
        synchronized (clipLock) {
            lastClientClipText = text;
            lastClientClipNs = System.nanoTime();
            latestGuestClipImg = null;
        }
        WaylandServer.setHostClipboardNative(utf8.length == 0 ? null : utf8);
    }

    private void onGuestClipboardText(String text) {
        if (!running || text == null) return;
        synchronized (clipLock) {
            latestGuestClipImg = null;
        }
        ClientSession[] snap = sessionSnapshot;
        if (!hasAnyLiveSessionIn(snap)) return;
        if (text.getBytes(StandardCharsets.UTF_8).length > CastProtocolLogic.MAX_CLIPBOARD_BYTES) return;
        long now = System.nanoTime();
        long seq;
        synchronized (clipLock) {
            if (text.equals(lastClientClipText) && (now - lastClientClipNs) < CLIP_ECHO_WINDOW_NS) return;
            if (text.equals(lastGuestClipText) && (now - lastGuestClipNs) < 500_000_000L) return;
            lastGuestClipText = text;
            lastGuestClipNs = now;
            seq = ++clipSeq;
        }
        String json = CastProtocolLogic.buildClipboardJson(text, seq);
        for (ClientSession s : snap) {
            if (s.alive && s.registered) s.queue.offerText(json);
        }
    }

    private void onGuestClipboardImage(String fileName, String mime, long sizeBytes) {
        if (!running || fileName == null || mime == null
                || sizeBytes <= 0L || sizeBytes > ClipboardLogic.MAX_IMAGE_BYTES) {
            return;
        }
        ClientSession[] snap = sessionSnapshot;
        if (!hasAnyLiveSessionIn(snap)) return;
        long now = System.nanoTime();
        long seq;
        synchronized (clipLock) {
            if (lastClientClipImgMime != null
                    && (now - lastClientClipImgNs) < CLIP_IMG_ECHO_WINDOW_NS
                    && sizeBytes == lastClientClipImgBytes
                    && mime.equals(lastClientClipImgMime)) {
                return;
            }
            if (fileName.equals(lastGuestClipImgFile) && (now - lastGuestClipImgNs) < CLIP_IMG_ECHO_WINDOW_NS) {
                return;
            }
            lastGuestClipImgFile = fileName;
            lastGuestClipImgNs = now;
            seq = ++clipSeq;
            latestGuestClipImg = new GuestClipImage(seq, fileName, mime, sizeBytes);
        }
        String json = CastProtocolLogic.buildClipboardImgJson(seq, mime, sizeBytes);
        for (ClientSession s : snap) {
            if (s.alive && s.registered) s.queue.offerText(json);
        }
    }

    private void recordClientClipImagePush(String mime, long sizeBytes) {
        synchronized (clipLock) {
            lastClientClipImgMime = mime;
            lastClientClipImgBytes = sizeBytes;
            lastClientClipImgNs = System.nanoTime();
            latestGuestClipImg = null;
        }
    }

    /* ======================== HTTP SIDE-CHANNEL: /drop & /clip/image ======================== */

    private boolean checkSideChannelAccess(OutputStream out, Map<String, String> headers,
                                           boolean duplicateOrigin, boolean duplicateHost,
                                           boolean duplicateAuth) throws IOException {
        boolean allowProxy = PrefsStore.isCastAllowRemoteProxy(appCtx);
        if (duplicateOrigin || duplicateHost || !CastProtocolLogic.isAllowedCastWsOrigin(
                headers.get("origin"), headers.get("host"), allowProxy, lanHttpActive)) {
            sendJson(out, 403, CastProtocolLogic.buildHttpErrorJson("forbidden"));
            return false;
        }
        String bearer = duplicateAuth ? null : CastProtocolLogic.parseBearerToken(headers.get("authorization"));
        if (bearer == null || !CastProtocolLogic.constantTimeEquals(token, bearer)) {
            sendJson(out, 401, CastProtocolLogic.buildHttpErrorJson("unauthorized"));
            return false;
        }
        if (!running || !hasAnyLiveSession()) {
            sendJson(out, 409, CastProtocolLogic.buildHttpErrorJson("no_session"));
            return false;
        }
        return true;
    }

    private static boolean tryAcquireSlot(AtomicInteger counter, int maxSlots) {
        while (true) {
            int cur = counter.get();
            if (cur >= maxSlots) return false;
            if (counter.compareAndSet(cur, cur + 1)) return true;
        }
    }

    private static void maybeSendContinue(OutputStream out, Map<String, String> headers) throws IOException {
        String expect = headers.get("expect");
        if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    private String resolveInstanceIdForCastWindow(int winId) {
        String instId = WaylandServer.resolveInstanceIdForWindow(winId);
        if (instId == null || instId.isEmpty()) {
            int pid = WaylandServer.clientPid(winId);
            if (pid > 0) instId = LinuxService.instanceIdForPid(pid);
        }
        if (instId == null || instId.isEmpty()) {
            instId = LinuxService.soleRunningInstanceId();
        }
        return instId != null ? instId : "";
    }

    private static String clampFileNameUtf8(String name) {
        if (name == null || name.isEmpty()) return "drop";
        if (name.getBytes(StandardCharsets.UTF_8).length <= 200) return name;
        int dot = name.lastIndexOf('.');
        String ext = (dot > 0 && name.length() - dot <= 12) ? name.substring(dot) : "";
        String stem = ext.isEmpty() ? name : name.substring(0, dot);
        int maxStemBytes = Math.max(16, 200 - ext.getBytes(StandardCharsets.UTF_8).length);
        StringBuilder sb = new StringBuilder(stem.length());
        int bytes = 0;
        for (int i = 0; i < stem.length(); ) {
            int cp = stem.codePointAt(i);
            int cc = Character.charCount(cp);
            int cpBytes = (cp <= 0x7f) ? 1 : (cp <= 0x7ff ? 2 : (cp <= 0xffff ? 3 : 4));
            if (bytes + cpBytes > maxStemBytes) break;
            sb.appendCodePoint(cp);
            bytes += cpBytes;
            i += cc;
        }
        String clamped = sb.toString().trim();
        return (clamped.isEmpty() ? "drop" : clamped) + ext;
    }

    private static void closeFdQuietly(FileDescriptor fd) {
        if (fd != null) {
            try { Os.close(fd); } catch (Throwable ignored) {}
        }
    }

    private static boolean isSafeDirWithin(File dir, String allowedCanonPrefix) {
        if (dir == null || allowedCanonPrefix == null || allowedCanonPrefix.isEmpty()) return false;
        try {
            StructStat st = Os.lstat(dir.getPath());
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) return false;
            return dir.getCanonicalPath().startsWith(allowedCanonPrefix);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static DropFileHandle openUniqueDropFileLocked(File stageDir, String dndCanonPrefix, String baseName)
            throws IOException {
        if (!isSafeDirWithin(stageDir, dndCanonPrefix)) {
            throw new IOException("Unsafe drop staging directory");
        }
        int dot = baseName.lastIndexOf('.');
        String stem = dot > 0 ? baseName.substring(0, dot) : baseName;
        String ext = dot > 0 ? baseName.substring(dot) : "";
        for (int attempt = 0; attempt <= 1000; attempt++) {
            String name;
            if (attempt == 0) {
                name = baseName;
            } else if (attempt < 1000) {
                name = stem + "-" + attempt + ext;
            } else {
                name = System.currentTimeMillis() + "-" + baseName;
            }
            File candidate = new File(stageDir, name);
            FileDescriptor fd = null;
            try {
                fd = Os.open(
                    candidate.getPath(),
                    OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL
                        | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    0600);
                StructStat fst = Os.fstat(fd);
                if (!OsConstants.S_ISREG(fst.st_mode)) {
                    closeFdQuietly(fd);
                    throw new IOException("Drop target is not a regular file");
                }
                return new DropFileHandle(candidate, fd);
            } catch (ErrnoException e) {
                closeFdQuietly(fd);
                if (e.errno == OsConstants.EEXIST) continue;
                throw new IOException("Open drop target failed: " + e.getMessage(), e);
            }
        }
        throw new IOException("Unable to reserve unique drop file");
    }

    private static void applyRemainingTimeout(Socket sock, long deadlineNs, int maxIdleMs) throws IOException {
        long remNs = deadlineNs - System.nanoTime();
        if (remNs <= 0L) throw new SocketTimeoutException("Deadline exceeded");
        int remMs = (int) Math.min((long) maxIdleMs, Math.max(1L, (remNs + 999_999L) / 1_000_000L));
        sock.setSoTimeout(remMs);
    }

    private List<File> collectExpiredDropDirsLocked(long nowMs) {
        List<File> expired = null;
        for (Iterator<Map.Entry<String, DropBatch>> it = dropBatches.entrySet().iterator(); it.hasNext(); ) {
            DropBatch b = it.next().getValue();
            if (b.inFlightCount == 0 && !b.delivered
                    && (nowMs - b.lastActivityMs) >= CastProtocolLogic.DROP_BATCH_TTL_MS) {
                it.remove();
                b.aborted = true;
                DndBridge.unregisterActiveBatchDir(b.stageDir);
                if (expired == null) expired = new ArrayList<>();
                expired.add(b.stageDir);
            }
        }
        return expired;
    }

    private void cleanupPendingDropBatches(boolean markInFlightAborted) {
        List<File> toDelete = new ArrayList<>();
        synchronized (dropLock) {
            for (Iterator<Map.Entry<String, DropBatch>> it = dropBatches.entrySet().iterator(); it.hasNext(); ) {
                DropBatch b = it.next().getValue();
                if (b.delivered) {
                    it.remove();
                    continue;
                }
                if (b.inFlightCount == 0) {
                    it.remove();
                    b.aborted = true;
                    DndBridge.unregisterActiveBatchDir(b.stageDir);
                    toDelete.add(b.stageDir);
                } else if (markInFlightAborted) {
                    it.remove();
                    b.aborted = true;
                }
            }
        }
        for (File dir : toDelete) {
            PosixFs.deleteRecursive(dir);
        }
    }

    private void armDropBatchExpiryLocked(long targetAtMs) {
        if (!running) return;
        if (nextDropExpiryAtMs > 0L && nextDropExpiryAtMs <= targetAtMs) {
            return;
        }
        nextDropExpiryAtMs = targetAtMs;
        long delayMs = Math.max(500L, targetAtMs - SystemClock.uptimeMillis());
        WaylandServer.MAIN.removeCallbacks(dropExpiryTickOnMain);
        WaylandServer.MAIN.postDelayed(dropExpiryTickOnMain, delayMs);
    }

    private void dispatchDropBatchExpiryFromMain() {
        if (!running) return;
        try {
            ctrlExec.execute(this::expireStaleDropBatchesOnCtrl);
        } catch (Throwable ignored) {}
    }

    private void expireStaleDropBatchesOnCtrl() {
        if (!running) return;
        long nowMs = SystemClock.uptimeMillis();
        List<File> expired;
        synchronized (dropLock) {
            nextDropExpiryAtMs = 0L;
            expired = collectExpiredDropDirsLocked(nowMs);
            long earliestTargetAtMs = Long.MAX_VALUE;
            for (DropBatch b : dropBatches.values()) {
                if (!b.delivered) {
                    long targetAt = b.lastActivityMs + CastProtocolLogic.DROP_BATCH_TTL_MS + 250L;
                    if (targetAt < earliestTargetAtMs) earliestTargetAtMs = targetAt;
                }
            }
            if (earliestTargetAtMs < Long.MAX_VALUE && running) {
                armDropBatchExpiryLocked(earliestTargetAtMs);
            }
        }
        if (expired != null) {
            for (File d : expired) PosixFs.deleteRecursive(d);
        }
    }

    private void rollbackDropUpload(DropBatch batch, int index, long contentLength, File dest) {
        if (dest != null) {
            PosixFs.removeIfFileOrSymlink(dest);
        }
        File dirToDelete = null;
        synchronized (dropLock) {
            batch.inFlightCount = Math.max(0, batch.inFlightCount - 1);
            if (index >= 0 && index < batch.count && !batch.completed[index]) {
                batch.claimed[index] = false;
                batch.reservedBytes = Math.max(0L, batch.reservedBytes - contentLength);
            }
            if (batch.inFlightCount == 0 && !batch.delivered && (batch.aborted || batch.completedCount == 0)) {
                dropBatches.remove(batch.batchId, batch);
                DndBridge.unregisterActiveBatchDir(batch.stageDir);
                dirToDelete = batch.stageDir;
            }
        }
        if (dirToDelete != null) {
            PosixFs.deleteRecursive(dirToDelete);
        }
    }

    private void handleHttpDrop(Socket sock, InputStream in, OutputStream out,
                                String method, Map<String, String> headers,
                                boolean duplicateOrigin, boolean duplicateHost,
                                boolean duplicateAuth, boolean duplicateContentLength) throws IOException {
        if (!"POST".equals(method)) {
            sendJson(out, 405, CastProtocolLogic.buildHttpErrorJson("method_not_allowed"), "POST");
            return;
        }
        if (!checkSideChannelAccess(out, headers, duplicateOrigin, duplicateHost, duplicateAuth)) {
            return;
        }
        String uploaderPeer = extractPeerIp(sock);
        CastProtocolLogic.ContentLengthResult cl = CastProtocolLogic.parseContentLength(
            headers.get("content-length"), duplicateContentLength,
            headers.containsKey("transfer-encoding"), 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        if (!cl.ok) {
            sendJson(out, cl.httpStatus, CastProtocolLogic.buildHttpErrorJson(cl.errorMsg));
            return;
        }
        CastProtocolLogic.DropHeaders dh = CastProtocolLogic.parseDropHeaders(
            headers.get("x-cast-win"), headers.get("x-cast-x"), headers.get("x-cast-y"),
            headers.get("x-cast-name"), headers.get("x-cast-mime"),
            headers.get("x-cast-batch"), headers.get("x-cast-index"), headers.get("x-cast-count"));
        if (!dh.ok) {
            sendJson(out, dh.httpStatus, CastProtocolLogic.buildHttpErrorJson(dh.errorMsg));
            return;
        }
        CastAtlasLogic.AtlasLayout initialLay = curLayout;
        CastAtlasLogic.Tile initialTile = (initialLay != null) ? initialLay.findTile(dh.winId) : null;
        if (initialTile == null || !WaylandServer.isWindowOpen(dh.winId)) {
            sendJson(out, 404, CastProtocolLogic.buildHttpErrorJson("window_not_found"));
            return;
        }
        String instId = resolveInstanceIdForCastWindow(dh.winId);
        File rtDir = !instId.isEmpty() ? LinuxService.sessionRtDir(instId) : null;
        if (rtDir == null) {
            sendJson(out, 409, CastProtocolLogic.buildHttpErrorJson("no_instance"));
            return;
        }
        if (!tryAcquireSlot(activeDropUploads, CastProtocolLogic.MAX_CONCURRENT_DROPS)) {
            sendJson(out, 429, CastProtocolLogic.buildHttpErrorJson("too_many_requests"));
            return;
        }

        try {
            String rtCanon;
            try {
                rtCanon = rtDir.getCanonicalPath();
            } catch (IOException e) {
                sendJson(out, 500, CastProtocolLogic.buildHttpErrorJson("stage_failed"));
                return;
            }
            String rtCanonPrefix = rtCanon.endsWith(File.separator) ? rtCanon : (rtCanon + File.separator);
            File dndRoot = new File(rtDir, "dnd");
            if (!PosixFs.ensurePrivateDirNoFollow(dndRoot, 0700)) {
                sendJson(out, 500, CastProtocolLogic.buildHttpErrorJson("stage_failed"));
                return;
            }
            String dndCanon;
            try {
                dndCanon = dndRoot.getCanonicalPath();
            } catch (IOException e) {
                sendJson(out, 500, CastProtocolLogic.buildHttpErrorJson("stage_failed"));
                return;
            }
            if (!dndCanon.startsWith(rtCanonPrefix)) {
                sendJson(out, 500, CastProtocolLogic.buildHttpErrorJson("stage_failed"));
                return;
            }
            String dndCanonPrefix = dndCanon.endsWith(File.separator) ? dndCanon : (dndCanon + File.separator);

            String batchId = (dh.batchId != null) ? dh.batchId : generateHex(8);
            long nowMs = SystemClock.uptimeMillis();
            List<File> expiredDirs;
            DropBatch batch = null;
            DropFileHandle destHandle = null;
            int errStatus = 0;
            String errMsg = null;

            synchronized (dropLock) {
                expiredDirs = collectExpiredDropDirsLocked(nowMs);
                DropBatch existing = dropBatches.get(batchId);
                if (existing != null) {
                    if (existing.count != dh.count || existing.winId != dh.winId
                            || !existing.instId.equals(instId) || existing.delivered || existing.aborted) {
                        errStatus = 409;
                        errMsg = "batch_mismatch";
                    } else if (!isSafeDirWithin(existing.stageDir, dndCanonPrefix)) {
                        errStatus = 500;
                        errMsg = "stage_failed";
                    } else if (existing.claimed[dh.index]) {
                        errStatus = 409;
                        errMsg = "duplicate_index";
                    } else if (existing.reservedBytes + cl.length > CastProtocolLogic.MAX_DROP_BATCH_BYTES) {
                        errStatus = 413;
                        errMsg = "batch_too_large";
                    } else {
                        batch = existing;
                    }
                } else {
                    if (dropBatches.size() >= MAX_PENDING_DROP_BATCHES) {
                        errStatus = 429;
                        errMsg = "too_many_batches";
                    } else {
                        String dirName = "cast-" + batchId;
                        File stageDir = new File(dndRoot, dirName);
                        if (PosixFs.existsLstat(stageDir)) {
                            errStatus = 409;
                            errMsg = "batch_exists";
                        } else {
                            DndBridge.registerActiveBatchDir(stageDir);
                            boolean dirCreated = false;
                            try {
                                Os.mkdir(stageDir.getPath(), 0700);
                                dirCreated = true;
                            } catch (ErrnoException e) {
                                DndBridge.unregisterActiveBatchDir(stageDir);
                                if (e.errno == OsConstants.EEXIST) {
                                    errStatus = 409;
                                    errMsg = "batch_exists";
                                } else {
                                    errStatus = 500;
                                    errMsg = "stage_failed";
                                }
                            }
                            if (dirCreated) {
                                if (!isSafeDirWithin(stageDir, dndCanonPrefix)) {
                                    DndBridge.unregisterActiveBatchDir(stageDir);
                                    PosixFs.deleteRecursive(stageDir);
                                    errStatus = 500;
                                    errMsg = "stage_failed";
                                } else {
                                    batch = new DropBatch(batchId, dirName, dndRoot, stageDir,
                                        instId, dh.winId, dh.x, dh.y, dh.count, nowMs);
                                    dropBatches.put(batchId, batch);
                                }
                            }
                        }
                    }
                }

                if (batch != null) {
                    String baseName = clampFileNameUtf8(
                        DndBridge.sanitizeCastFileName(dh.decodedName, dh.mime, "drop-" + (dh.index + 1)));
                    try {
                        destHandle = openUniqueDropFileLocked(batch.stageDir, dndCanonPrefix, baseName);
                        batch.claimed[dh.index] = true;
                        batch.reservedBytes += cl.length;
                        batch.inFlightCount++;
                        batch.lastActivityMs = nowMs;
                    } catch (IOException e) {
                        if (batch.inFlightCount == 0 && batch.completedCount == 0) {
                            dropBatches.remove(batch.batchId, batch);
                            DndBridge.unregisterActiveBatchDir(batch.stageDir);
                            if (expiredDirs == null) expiredDirs = new ArrayList<>();
                            expiredDirs.add(batch.stageDir);
                        }
                        batch = null;
                        errStatus = 500;
                        errMsg = "stage_failed";
                    }
                }
            }

            if (expiredDirs != null) {
                for (File d : expiredDirs) PosixFs.deleteRecursive(d);
            }
            if (batch == null || destHandle == null) {
                if (destHandle != null) closeFdQuietly(destHandle.fd);
                sendJson(out, errStatus > 0 ? errStatus : 500,
                    CastProtocolLogic.buildHttpErrorJson(errMsg != null ? errMsg : "stage_failed"));
                return;
            }

            final File dest = destHandle.file;
            final FileDescriptor destFd = destHandle.fd;
            /* Stream request body directly into the O_EXCL|O_NOFOLLOW fd (64 KiB buffer, zero heap buffering). */
            boolean streamOk = false;
            boolean rolledBack = false;
            int streamErrStatus = 0;
            String streamErrMsg = null;
            long uploadDeadlineNs = System.nanoTime() + CastProtocolLogic.DROP_MAX_UPLOAD_MS * 1_000_000L;
            try {
                maybeSendContinue(out, headers);
                if (cl.length > 0L) {
                    try (OutputStream fos = new BufferedOutputStream(new FileOutputStream(destFd), DROP_IO_BUF_BYTES)) {
                        byte[] buf = new byte[DROP_IO_BUF_BYTES];
                        long remaining = cl.length;
                        while (remaining > 0L) {
                            if (!running || !hasAnyLiveSession()) {
                                streamErrStatus = 409;
                                streamErrMsg = "no_session";
                                break;
                            }
                            applyRemainingTimeout(sock, uploadDeadlineNs, CastProtocolLogic.BODY_READ_TIMEOUT_MS);
                            int toRead = (int) Math.min(buf.length, remaining);
                            int r = in.read(buf, 0, toRead);
                            if (r < 0) {
                                streamErrStatus = 400;
                                streamErrMsg = "incomplete_body";
                                break;
                            }
                            if (r == 0) continue;
                            fos.write(buf, 0, r);
                            remaining -= r;
                        }
                        if (remaining == 0L && streamErrStatus == 0) {
                            fos.flush();
                            streamOk = true;
                        }
                    }
                } else {
                    streamOk = true;
                }
            } catch (SocketTimeoutException timeout) {
                streamErrStatus = 408;
                streamErrMsg = "timeout";
            } catch (IOException ioe) {
                boolean hasSession = running && hasAnyLiveSession();
                streamErrStatus = hasSession ? 500 : 409;
                streamErrMsg = hasSession ? "io_error" : "no_session";
            } finally {
                closeFdQuietly(destFd);
                if (!streamOk && !rolledBack) {
                    rolledBack = true;
                    rollbackDropUpload(batch, dh.index, cl.length, dest);
                }
            }
            if (!streamOk) {
                sendJson(out, streamErrStatus > 0 ? streamErrStatus : 500,
                    CastProtocolLogic.buildHttpErrorJson(streamErrMsg != null ? streamErrMsg : "io_error"));
                return;
            }

            boolean shouldDeliver = false;
            boolean abortedNow = false;
            File abortDirToDelete = null;
            synchronized (dropLock) {
                batch.inFlightCount = Math.max(0, batch.inFlightCount - 1);
                if (!running || !hasAnyLiveSession() || batch.aborted) {
                    abortedNow = true;
                    if (batch.inFlightCount == 0 && !batch.delivered) {
                        dropBatches.remove(batch.batchId, batch);
                        DndBridge.unregisterActiveBatchDir(batch.stageDir);
                        abortDirToDelete = batch.stageDir;
                    }
                } else {
                    if (!batch.completed[dh.index]) {
                        batch.completed[dh.index] = true;
                        batch.hostFiles[dh.index] = dest;
                        batch.guestPaths[dh.index] = DndBridge.GUEST_DND_DIR + "/" + batch.dirName + "/" + dest.getName();
                        batch.mimes[dh.index] = dh.mime;
                        batch.completedCount++;
                    }
                    long doneMs = SystemClock.uptimeMillis();
                    batch.lastActivityMs = doneMs;
                    if (batch.completedCount == batch.count && !batch.delivered) {
                        batch.delivered = true;
                        dropBatches.remove(batch.batchId, batch);
                        shouldDeliver = true;
                    } else if (!batch.delivered) {
                        armDropBatchExpiryLocked(doneMs + CastProtocolLogic.DROP_BATCH_TTL_MS + 250L);
                    }
                }
            }

            if (abortedNow) {
                if (abortDirToDelete != null) PosixFs.deleteRecursive(abortDirToDelete);
                sendJson(out, 409, CastProtocolLogic.buildHttpErrorJson("no_session"));
                return;
            }
            if (!shouldDeliver) {
                sendJson(out, 200, CastProtocolLogic.buildDropStagedJson(dh.index, batch.count));
                return;
            }

            /* Final file received: prune old batches and deliver to Wayland or X11. */
            try {
                if (!running || !hasAnyLiveSession()) {
                    PosixFs.deleteRecursive(batch.stageDir);
                    sendJson(out, 409, CastProtocolLogic.buildHttpErrorJson("no_session"));
                    return;
                }
                CastAtlasLogic.AtlasLayout lay = curLayout;
                CastAtlasLogic.Tile tile = (lay != null) ? lay.findTile(batch.winId) : null;
                if (tile == null || !WaylandServer.isWindowOpen(batch.winId)) {
                    PosixFs.deleteRecursive(batch.stageDir);
                    sendJson(out, 404, CastProtocolLogic.buildHttpErrorJson("window_not_found"));
                    return;
                }
                boolean isX11 = WaylandServer.isX11Window(batch.winId);
                String title = !tile.title.isEmpty() ? tile.title : WaylandServer.windowTitle(batch.winId);
                String appId = !tile.appId.isEmpty() ? tile.appId : WaylandServer.windowAppId(batch.winId);
                float sc = (float) tile.scale();
                float waylandPx = (float) (batch.logicalX * sc);
                float waylandPy = (float) (batch.logicalY * sc);
                int lw = tile.lw > 0 ? tile.lw : WaylandServer.windowClientWidth(batch.winId);
                int lh = tile.lh > 0 ? tile.lh : WaylandServer.windowClientHeight(batch.winId);
                if (lw <= 0) lw = 1280;
                if (lh <= 0) lh = 720;

                boolean accepted = DndBridge.deliverCastDrop(
                    batch.instId, batch.winId, isX11, title, appId,
                    waylandPx, waylandPy, (float) batch.logicalX, (float) batch.logicalY, lw, lh,
                    batch.dndRoot, batch.stageDir,
                    Arrays.asList(batch.hostFiles), Arrays.asList(batch.guestPaths), Arrays.asList(batch.mimes));

                String guestDir = DndBridge.GUEST_DND_DIR + "/" + batch.dirName;
                String targetKind = isX11 ? "X11" : "Wayland";
                String peer = !uploaderPeer.isEmpty() ? uploaderPeer : "unknown";
                AppLogStore.append(batch.instId, AppLogStore.CAT_EVENT, "aquicast",
                    "Cast drop " + (accepted ? "delivered" : "not accepted")
                        + " (" + targetKind + ", win=" + batch.winId + ", " + batch.count
                        + " file(s), peer=" + peer + ")");
                sendJson(out, 200, CastProtocolLogic.buildDropDeliveredJson(batch.count, accepted, guestDir));
            } finally {
                DndBridge.unregisterActiveBatchDir(batch.stageDir);
            }
        } finally {
            activeDropUploads.decrementAndGet();
        }
    }

    private void handleHttpClipImage(Socket sock, InputStream in, OutputStream out,
                                     String method, String query, Map<String, String> headers,
                                     boolean duplicateOrigin, boolean duplicateHost,
                                     boolean duplicateAuth, boolean duplicateContentLength) throws IOException {
        if ("POST".equals(method)) {
            handleHttpClipImagePost(sock, in, out, headers,
                duplicateOrigin, duplicateHost, duplicateAuth, duplicateContentLength);
        } else if ("GET".equals(method)) {
            handleHttpClipImageGet(out, query, headers, duplicateOrigin, duplicateHost, duplicateAuth);
        } else {
            sendJson(out, 405, CastProtocolLogic.buildHttpErrorJson("method_not_allowed"), "GET, POST");
        }
    }

    private void handleHttpClipImagePost(Socket sock, InputStream in, OutputStream out,
                                         Map<String, String> headers,
                                         boolean duplicateOrigin, boolean duplicateHost,
                                         boolean duplicateAuth, boolean duplicateContentLength) throws IOException {
        if (!checkSideChannelAccess(out, headers, duplicateOrigin, duplicateHost, duplicateAuth)) {
            return;
        }
        CastProtocolLogic.ContentLengthResult cl = CastProtocolLogic.parseContentLength(
            headers.get("content-length"), duplicateContentLength,
            headers.containsKey("transfer-encoding"), 1L, ClipboardLogic.MAX_IMAGE_BYTES);
        if (!cl.ok) {
            sendJson(out, cl.httpStatus, CastProtocolLogic.buildHttpErrorJson(cl.errorMsg));
            return;
        }
        if (!tryAcquireSlot(activeClipImageUploads, MAX_CONCURRENT_CLIP_IMAGE_UPLOADS)) {
            sendJson(out, 429, CastProtocolLogic.buildHttpErrorJson("too_many_requests"));
            return;
        }
        try {
            maybeSendContinue(out, headers);
            final long uploadDeadlineNs = System.nanoTime() + CastProtocolLogic.CLIP_IMAGE_MAX_UPLOAD_MS * 1_000_000L;
            InputStream boundedIn = new InputStream() {
                @Override public int read() throws IOException {
                    applyRemainingTimeout(sock, uploadDeadlineNs, CastProtocolLogic.BODY_READ_TIMEOUT_MS);
                    return in.read();
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    applyRemainingTimeout(sock, uploadDeadlineNs, CastProtocolLogic.BODY_READ_TIMEOUT_MS);
                    return in.read(b, off, len);
                }
            };
            WaylandClipboardBridge.HostImageResult res =
                WaylandClipboardBridge.stageHostImageFromStream(
                    appCtx, boundedIn, cl.length, CastProtocolLogic.CLIP_IMAGE_MAX_UPLOAD_MS,
                    () -> running && hasAnyLiveSession(), this::recordClientClipImagePush);
            switch (res.status) {
                case OK:
                    sendJson(out, 200, CastProtocolLogic.buildClipImageOkJson(res.detectedMime, res.writtenBytes));
                    return;
                case UNSUPPORTED_IMAGE:
                    sendJson(out, 415, CastProtocolLogic.buildHttpErrorJson("unsupported_image"));
                    return;
                case TOO_LARGE:
                    sendJson(out, 413, CastProtocolLogic.buildHttpErrorJson("payload_too_large"));
                    return;
                case EMPTY_BODY:
                    sendJson(out, 400, CastProtocolLogic.buildHttpErrorJson("empty_body"));
                    return;
                case INCOMPLETE_BODY:
                    sendJson(out, 400, CastProtocolLogic.buildHttpErrorJson("incomplete_body"));
                    return;
                case TIMEOUT:
                    sendJson(out, 408, CastProtocolLogic.buildHttpErrorJson("timeout"));
                    return;
                case SERVER_STOPPED:
                    sendJson(out, 409, CastProtocolLogic.buildHttpErrorJson("no_session"));
                    return;
                default:
                    sendJson(out, 500, CastProtocolLogic.buildHttpErrorJson("io_error"));
                    return;
            }
        } finally {
            activeClipImageUploads.decrementAndGet();
        }
    }

    private void handleHttpClipImageGet(OutputStream out, String query, Map<String, String> headers,
                                        boolean duplicateOrigin, boolean duplicateHost,
                                        boolean duplicateAuth) throws IOException {
        if (!checkSideChannelAccess(out, headers, duplicateOrigin, duplicateHost, duplicateAuth)) {
            return;
        }
        CastProtocolLogic.SeqQueryResult seqQ = CastProtocolLogic.parseOptionalSeqQuery(query);
        if (!seqQ.ok) {
            sendJson(out, 400, CastProtocolLogic.buildHttpErrorJson("invalid_seq"));
            return;
        }
        GuestClipImage img;
        synchronized (clipLock) {
            img = latestGuestClipImg;
        }
        if (img == null || (seqQ.hasSeq && img.seq != seqQ.seq)) {
            sendJson(out, 404, CastProtocolLogic.buildHttpErrorJson("not_found"));
            return;
        }

        OronixClipProvider.OpenedClipFile opened;
        try {
            opened = OronixClipProvider.openValidatedFile(appCtx, img.fileName, ClipboardLogic.MAX_IMAGE_BYTES);
        } catch (FileNotFoundException | SecurityException e) {
            sendJson(out, 404, CastProtocolLogic.buildHttpErrorJson("not_found"));
            return;
        }

        try (ParcelFileDescriptor closePfd = opened.pfd;
             InputStream fis = new ParcelFileDescriptor.AutoCloseInputStream(closePfd)) {
            StringBuilder hdr = new StringBuilder(224);
            hdr.append("HTTP/1.1 200 OK\r\n")
               .append("Content-Type: ").append(opened.mime).append("\r\n")
               .append("Content-Length: ").append(opened.sizeBytes).append("\r\n")
               .append("Cache-Control: no-store\r\n")
               .append("X-Content-Type-Options: nosniff\r\n")
               .append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            byte[] buf = new byte[DROP_IO_BUF_BYTES];
            long remaining = opened.sizeBytes;
            while (remaining > 0L) {
                int toRead = (int) Math.min(buf.length, remaining);
                int r = fis.read(buf, 0, toRead);
                if (r < 0) break;
                if (r > 0) {
                    out.write(buf, 0, r);
                    remaining -= r;
                }
            }
            out.flush();
        }
    }

    private boolean isKeyHeldByOtherSessionLocked(ClientSession excludeSession, int winId, int code) {
        for (Map.Entry<ClientSession, Map<Integer, Set<Integer>>> e : pressedKeysBySession.entrySet()) {
            if (e.getKey() == excludeSession) continue;
            Set<Integer> keys = e.getValue().get(winId);
            if (keys != null && keys.contains(code)) return true;
        }
        return false;
    }

    private void releaseSessionPressedKeysLocked(ClientSession session) {
        if (session == null) return;
        Map<Integer, Set<Integer>> byWin = pressedKeysBySession.remove(session);
        if (byWin == null || byWin.isEmpty()) return;
        int ts = (int) (SystemClock.uptimeMillis() & 0xffffffffL);
        for (Map.Entry<Integer, Set<Integer>> e : byWin.entrySet()) {
            int winId = e.getKey();
            for (int code : e.getValue()) {
                if (!isKeyHeldByOtherSessionLocked(session, winId, code)) {
                    WaylandServer.key(winId, ts, code, 0, 0, -1);
                }
            }
        }
    }

    private void releaseSessionWindowPressedKeysLocked(ClientSession session, int winId) {
        if (session == null || winId <= 0) return;
        Map<Integer, Set<Integer>> byWin = pressedKeysBySession.get(session);
        if (byWin == null) return;
        Set<Integer> keys = byWin.remove(winId);
        if (byWin.isEmpty()) pressedKeysBySession.remove(session);
        if (keys == null || keys.isEmpty()) return;
        int ts = (int) (SystemClock.uptimeMillis() & 0xffffffffL);
        for (int code : keys) {
            if (!isKeyHeldByOtherSessionLocked(session, winId, code)) {
                WaylandServer.key(winId, ts, code, 0, 0, -1);
            }
        }
    }

    private void releaseWindowPressedKeysAllSessionsLocked(int winId) {
        if (winId <= 0) return;
        Set<Integer> toRelease = null;
        for (Iterator<Map.Entry<ClientSession, Map<Integer, Set<Integer>>>> it =
                 pressedKeysBySession.entrySet().iterator(); it.hasNext(); ) {
            Map<Integer, Set<Integer>> byWin = it.next().getValue();
            Set<Integer> keys = byWin.remove(winId);
            if (keys != null && !keys.isEmpty()) {
                if (toRelease == null) toRelease = new HashSet<>();
                toRelease.addAll(keys);
            }
            if (byWin.isEmpty()) it.remove();
        }
        if (toRelease != null) {
            int ts = (int) (SystemClock.uptimeMillis() & 0xffffffffL);
            for (int code : toRelease) {
                WaylandServer.key(winId, ts, code, 0, 0, -1);
            }
        }
    }

    private boolean focusWindowForSessionLocked(ClientSession session, int winId, PreemptedLock[] preemptedOut) {
        if (!isSessionActive(session) || winId <= 0) return false;
        boolean changed = (focusedSession != session || focusedWinId != winId);
        if (lockedSession != null && (lockedSession != session || lockedPtrWinId != winId)) {
            ClientSession prevLockSess = lockedSession;
            int prevLocked = lockedPtrWinId;
            lockedSession = null;
            lockedPtrWinId = 0;
            if (prevLocked > 0) {
                WaylandServer.setStreamPointerLock(prevLocked, false);
                if (preemptedOut != null && prevLockSess != session) {
                    preemptedOut[0] = new PreemptedLock(prevLockSess, prevLocked);
                }
            }
        }
        if (focusedSession != null && focusedSession != session) {
            releaseSessionPressedKeysLocked(focusedSession);
        }
        if (focusedWinId > 0 && focusedWinId != winId) {
            releaseSessionWindowPressedKeysLocked(focusedSession, focusedWinId);
            WaylandServer.setFocus(focusedWinId, false);
        }
        if (changed) {
            lastKeyMods = 0;
        }
        focusedSession = session;
        focusedWinId = winId;
        WaylandServer.setFocus(winId, true);
        return changed;
    }

    private void notifyPreemptedLock(PreemptedLock preempted) {
        if (preempted != null && preempted.winId > 0 && isSessionActive(preempted.session)) {
            preempted.session.queue.offerText(CastProtocolLogic.buildWinMetaJson(
                preempted.winId, null, null, Boolean.FALSE));
        }
    }

    private void maybeRefreshWantPtrLockForSession(ClientSession session, int winId) {
        if (winId <= 0 || !isSessionActive(session)) return;
        CastAtlasLogic.AtlasLayout lay = curLayout;
        CastAtlasLogic.Tile t = lay != null ? lay.findTile(winId) : null;
        if (t == null || !t.ptrLocked) return;
        boolean alreadyLockedBySelf;
        synchronized (inputLock) {
            alreadyLockedBySelf = (lockedSession == session && lockedPtrWinId == winId);
        }
        if (!alreadyLockedBySelf && isSessionActive(session)) {
            session.queue.offerText(CastProtocolLogic.buildWinMetaJson(
                winId, null, null, Boolean.TRUE));
        }
    }

    private void maybePromoteCulledWindow(int winId) {
        if (winId <= 0 || !running) return;
        CastAtlasLogic.AtlasLayout lay = curLayout;
        CastAtlasLogic.Tile t = (lay != null) ? lay.findTile(winId) : null;
        if (t != null && t.streamId <= 0) {
            WaylandServer.MAIN.post(this::dispatchWindowReconcileFromMain);
        }
    }

    private void onSessionDisconnectedInputCleanup(ClientSession session) {
        if (session == null) return;
        synchronized (inputLock) {
            releaseSessionPressedKeysLocked(session);
            if (lockedSession == session) {
                int prevLocked = lockedPtrWinId;
                lockedSession = null;
                lockedPtrWinId = 0;
                if (prevLocked > 0) WaylandServer.setStreamPointerLock(prevLocked, false);
            }
            if (focusedSession == session) {
                int prevFocus = focusedWinId;
                focusedSession = null;
                focusedWinId = 0;
                lastKeyMods = 0;
                if (prevFocus > 0) WaylandServer.setFocus(prevFocus, false);
            }
        }
    }

    private void releaseAllPressedKeys() {
        synchronized (inputLock) {
            Map<Integer, Set<Integer>> allByWin = new HashMap<>();
            for (Map<Integer, Set<Integer>> byWin : pressedKeysBySession.values()) {
                for (Map.Entry<Integer, Set<Integer>> e : byWin.entrySet()) {
                    allByWin.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
                }
            }
            pressedKeysBySession.clear();
            int ts = (int) (SystemClock.uptimeMillis() & 0xffffffffL);
            for (Map.Entry<Integer, Set<Integer>> e : allByWin.entrySet()) {
                int winId = e.getKey();
                for (int code : e.getValue()) {
                    WaylandServer.key(winId, ts, code, 0, 0, -1);
                }
            }
            int prevLocked = lockedPtrWinId;
            int prevFocus = focusedWinId;
            lockedSession = null;
            lockedPtrWinId = 0;
            focusedSession = null;
            focusedWinId = 0;
            lastKeyMods = 0;
            lastKeyLocked = 0;
            lastWheelWinId = 0;
            lastWheelPx = Float.NaN;
            lastWheelPy = Float.NaN;
            if (prevLocked > 0) WaylandServer.setStreamPointerLock(prevLocked, false);
            if (prevFocus > 0) WaylandServer.setFocus(prevFocus, false);
        }
    }

    private void syncFocusWithLayout(CastAtlasLogic.AtlasLayout layout) {
        if (layout == null || layout.tiles.isEmpty()) return;
        synchronized (inputLock) {
            if (focusedWinId > 0 && layout.findTile(focusedWinId) != null
                    && (focusedSession == null || isSessionActive(focusedSession))) {
                return;
            }
            focusedSession = null;
            focusedWinId = 0;
            lastKeyMods = 0;
            int target = 0;
            for (CastAtlasLogic.Tile t : layout.tiles) {
                if (t.focused && t.streamId > 0) {
                    target = t.winId;
                    break;
                }
            }
            if (target <= 0) {
                for (CastAtlasLogic.Tile t : layout.tiles) {
                    if (t.streamId > 0) {
                        target = t.winId;
                        break;
                    }
                }
            }
            if (target > 0) {
                focusedWinId = target;
                WaylandServer.setFocus(target, true);
            }
        }
    }

    private void syncLockedPointerWithLayout(CastAtlasLogic.AtlasLayout layout, boolean reapplyIfVisible) {
        PreemptedLock cleared = null;
        synchronized (inputLock) {
            if (lockedPtrWinId <= 0) return;
            CastAtlasLogic.Tile t = layout != null ? layout.findTile(lockedPtrWinId) : null;
            if (t == null || t.streamId <= 0
                    || (lockedSession != null && !isSessionActive(lockedSession))) {
                ClientSession prevLockSess = lockedSession;
                int prevLocked = lockedPtrWinId;
                lockedSession = null;
                lockedPtrWinId = 0;
                WaylandServer.setStreamPointerLock(prevLocked, false);
                if (prevLockSess != null && isSessionActive(prevLockSess)) {
                    cleared = new PreemptedLock(prevLockSess, prevLocked);
                }
            } else if (reapplyIfVisible) {
                /* Re-apply idempotently after setStreamLayout to heal ptr_lock racing with encoder reopen/uncull. */
                WaylandServer.setStreamPointerLock(lockedPtrWinId, true);
            }
        }
        notifyPreemptedLock(cleared);
    }

    private boolean isLauncherAllowed(ClientSession session) {
        if (session == null) return false;
        boolean allowed = CastProtocolLogic.isLauncherAllowedForSession(
            lanHttpActive, session.peerIp, PrefsStore.isCastAllowLanLauncher(appCtx));
        session.launcherAllowed = allowed;
        return allowed;
    }

    private void handleViewport(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        if (!isSessionActive(session)) return;
        WaylandServer.MAIN.post(() -> {
            if (!isSessionActive(session)) return;
            List<CastAtlasLogic.WindowSpec> specs = snapshotWindowsOnMain();
            try {
                ctrlExec.execute(() -> applyViewportUpdate(session, msg, specs));
            } catch (Throwable ignored) {}
        });
    }

    private void applyViewportUpdate(ClientSession session, CastProtocolLogic.ControlMessage msg,
                                     List<CastAtlasLogic.WindowSpec> specs) {
        synchronized (encoderLock) {
            if (!isSessionActive(session) || !session.activated) return;
            session.applyViewport(msg);

            List<ClientSession> activeSessions = snapshotActivatedSessions();
            if (activeSessions.isEmpty()) return;
            List<CastAtlasLogic.ClientView> views = snapshotClientViews(activeSessions);
            if (views.size() == 1) {
                CastAtlasLogic.ClientView single = views.get(0);
                if (single.vw <= 0 || single.vh <= 0) {
                    if (!msg.hasMode && !msg.hasWs && !msg.hasVisible
                            && (msg.visible == null || msg.visible.isEmpty())) return;
                    cancelViewportReopenTimerLocked();
                    reconcileAllLocked(specs, false, null);
                    return;
                }
            }

            if (codec == null) {
                cancelViewportReopenTimerLocked();
                reconcileAllLocked(specs, false, null);
                return;
            }

            boolean allow4k = PrefsStore.isCastAllow4k(appCtx);
            String activeProfile = resolveSharedProfileLocked(activeSessions);
            CodecProbe probe = probeForProfile(activeProfile);
            if (views.size() >= 2) {
                List<Integer> visibleIds = CastAtlasLogic.selectFanOutVisibleIds(specs, views);
                if (visibleIds.size() >= 2 || visibleIds.isEmpty()) {
                    cancelViewportReopenTimerLocked();
                    reconcileAllLocked(specs, false, null);
                    return;
                }
                CastAtlasLogic.ClientView masterView = resolveMasterView(specs, views, visibleIds);
                if (masterView == null || masterView.vw <= 0 || masterView.vh <= 0) {
                    cancelViewportReopenTimerLocked();
                    reconcileAllLocked(specs, false, null);
                    return;
                }
                CastAtlasLogic.CanvasChoice rawTarget = CastAtlasLogic.computeAdaptiveCanvas(
                    masterView.vw, masterView.vh, masterView.dpr, allow4k, probe.caps);
                int[] safe = verifyEncoderSize(probe, rawTarget.canvasW, rawTarget.canvasH);
                if (!CastAtlasLogic.shouldReopenCanvas(curCanvasW, curCanvasH, safe[0], safe[1])) {
                    cancelViewportReopenTimerLocked();
                    reconcileAllLocked(specs, true, null);
                } else {
                    reconcileAllLocked(specs, true, null);
                    if (codec != null) scheduleViewportReopenTimerLocked();
                }
                return;
            }

            CastAtlasLogic.ClientView single = views.get(0);
            CastAtlasLogic.CanvasChoice rawTarget = CastAtlasLogic.computeAdaptiveCanvas(
                single.vw, single.vh, single.dpr, allow4k, probe.caps);
            int[] safe = verifyEncoderSize(probe, rawTarget.canvasW, rawTarget.canvasH);
            int targetW = safe[0];
            int targetH = safe[1];

            if (!CastAtlasLogic.shouldReopenCanvas(curCanvasW, curCanvasH, targetW, targetH)) {
                cancelViewportReopenTimerLocked();
                reconcileAllLocked(specs, true, null);
            } else {
                reconcileAllLocked(specs, true, null);
                if (codec != null) scheduleViewportReopenTimerLocked();
            }
        }
    }

    private void scheduleViewportReopenTimerLocked() {
        final long seq = viewportReopenSeq.incrementAndGet();
        viewportReopenPending = true;
        Runnable old = pendingViewportReopenRunnable;
        if (old != null) WaylandServer.MAIN.removeCallbacks(old);
        Runnable nextTask = () -> onViewportReopenTimer(seq);
        pendingViewportReopenRunnable = nextTask;
        WaylandServer.MAIN.postDelayed(nextTask, CastAtlasLogic.VIEWPORT_REOPEN_DEBOUNCE_MS);
    }

    private void cancelViewportReopenTimerLocked() {
        viewportReopenSeq.incrementAndGet();
        viewportReopenPending = false;
        Runnable old = pendingViewportReopenRunnable;
        if (old != null) {
            WaylandServer.MAIN.removeCallbacks(old);
            pendingViewportReopenRunnable = null;
        }
    }

    private void onViewportReopenTimer(long seq) {
        if (!running || seq != viewportReopenSeq.get() || !hasAnyLiveSession()) return;
        List<CastAtlasLogic.WindowSpec> specs = snapshotWindowsOnMain();
        try {
            ctrlExec.execute(() -> {
                synchronized (encoderLock) {
                    if (!running || seq != viewportReopenSeq.get()) return;
                    viewportReopenPending = false;
                    pendingViewportReopenRunnable = null;
                    if (snapshotActivatedSessions().isEmpty()) return;
                    reconcileAllLocked(specs, false, null);
                }
            });
        } catch (Throwable ignored) {}
    }

    private void handleAppListReq(ClientSession session) {
        if (!isSessionActive(session)) return;
        long nowMs = SystemClock.uptimeMillis();
        if (!CastProtocolLogic.canFetchAppListNow(session.lastAppListReqMs, nowMs)) {
            return;
        }
        session.lastAppListReqMs = nowMs;
        if (!isLauncherAllowed(session)) {
            session.queue.offerText(CastProtocolLogic.buildAppListJson(
                false, "lan_disabled", Collections.emptyList()));
            return;
        }
        try {
            ctrlExec.execute(() -> sendAppListOnCtrl(session));
        } catch (Throwable ignored) {}
    }

    private void sendAppListOnCtrl(ClientSession session) {
        if (!isSessionActive(session)) return;
        if (!isLauncherAllowed(session)) {
            session.queue.offerText(CastProtocolLogic.buildAppListJson(
                false, "lan_disabled", Collections.emptyList()));
            return;
        }
        List<Instance> all = InstanceStore.list(appCtx);
        List<CastProtocolLogic.AppLauncherItem> items = new ArrayList<>();
        for (Instance inst : all) {
            if (inst == null || inst.id == null || inst.id.isEmpty()) continue;
            if (!SessionManager.isRunning(inst.id)) continue;
            List<AppCatalog.LinuxApp> apps = AppCatalog.scan(inst, false);
            String instName = (inst.name != null && !inst.name.isEmpty()) ? inst.name : inst.id;
            for (AppCatalog.LinuxApp app : apps) {
                if (app == null || app.terminal || app.desktopWm) continue;
                if (!AppCatalog.isVisible(inst, app)) continue;
                if (!CastProtocolLogic.isValidLauncherId(app.key)) continue;
                String name = (app.name != null && !app.name.isEmpty()) ? app.name : app.key;
                items.add(new CastProtocolLogic.AppLauncherItem(inst.id, instName, app.key, name));
            }
        }
        items.sort((a, b) -> {
            int c = a.instName.compareToIgnoreCase(b.instName);
            if (c != 0) return c;
            c = a.name.compareToIgnoreCase(b.name);
            if (c != 0) return c;
            return a.appKey.compareToIgnoreCase(b.appKey);
        });
        if (items.size() > CastProtocolLogic.MAX_LAUNCHER_APPS) {
            items = items.subList(0, CastProtocolLogic.MAX_LAUNCHER_APPS);
        }
        session.queue.offerText(CastProtocolLogic.buildAppListJson(true, "", items));
    }

    private void handleAppLaunch(ClientSession session, CastProtocolLogic.ControlMessage msg) {
        if (!isSessionActive(session)) return;
        String instId = msg.instId;
        String appKey = msg.appKey;
        final int targetWs = CastProtocolLogic.normalizeWorkspaceId(
            msg.hasWs ? msg.ws : session.getWorkspaceId());
        if (!isLauncherAllowed(session)) {
            session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(instId, appKey, false, "lan_disabled"));
            return;
        }
        if (!CastProtocolLogic.isValidLauncherId(instId) || !CastProtocolLogic.isValidLauncherId(appKey)) {
            session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(instId, appKey, false, "invalid_args"));
            return;
        }
        long nowMs = SystemClock.uptimeMillis();
        synchronized (launchLock) {
            if (!CastProtocolLogic.canLaunchNow(lastLaunchMs, nowMs)) {
                session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(instId, appKey, false, "rate_limited"));
                return;
            }
            lastLaunchMs = nowMs;
        }
        try {
            ctrlExec.execute(() -> {
                if (!isSessionActive(session)) return;
                if (!isLauncherAllowed(session)) {
                    session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(
                        instId, appKey, false, "lan_disabled"));
                    return;
                }
                Instance inst = InstanceStore.find(appCtx, instId);
                if (inst == null || SessionManager.getRunningSession(inst.id) == null) {
                    session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(
                        instId, appKey, false, "not_running"));
                    return;
                }
                AppCatalog.LinuxApp app = AppCatalog.findAppNoRescan(inst, appKey);
                if (app == null || app.terminal || app.desktopWm || !AppCatalog.isVisible(inst, app)) {
                    session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(
                        instId, appKey, false, "not_found"));
                    return;
                }
                String appName = (app.name != null && !app.name.isEmpty()) ? app.name : app.key;
                Set<Integer> existingIds = snapshotExistingWinIdsForLaunch();
                long launchAtMs = SystemClock.uptimeMillis();
                PendingWsLaunch pending = new PendingWsLaunch(
                    targetWs, inst.id, app.key, appName, launchAtMs, existingIds);
                synchronized (workspaceLock) {
                    pruneExpiredPendingLaunchesLocked(launchAtMs);
                    while (pendingWsLaunches.size() >= MAX_PENDING_WS_LAUNCHES) {
                        pendingWsLaunches.remove(0);
                    }
                    pendingWsLaunches.add(pending);
                }
                boolean launched = false;
                try {
                    launched = LinuxService.launchAppIfRunning(appCtx, inst.id, app.key);
                } finally {
                    if (!launched) {
                        synchronized (workspaceLock) {
                            pendingWsLaunches.remove(pending);
                        }
                    }
                }
                if (!launched) {
                    session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(
                        instId, appKey, false, "not_running"));
                    return;
                }
                String peer = !session.peerIp.isEmpty() ? session.peerIp : "unknown";
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "aquicast",
                    "Remote launch: " + appName + " (ws=" + targetWs + ", peer=" + peer + ")");
                WaylandServer.MAIN.post(() -> Toast.makeText(
                    appCtx, I18n.t(S.cast_toast_remote_launch, appName), Toast.LENGTH_SHORT).show());
                session.queue.offerText(CastProtocolLogic.buildAppLaunchAckJson(instId, appKey, true, ""));
            });
        } catch (Throwable ignored) {}
    }

    /* ======================== LAYOUT, ENCODER & DRAIN ======================== */

    private Set<Integer> snapshotExistingWinIdsForLaunch() {
        Set<Integer> known = lastKnownOpenWinIds;
        CastAtlasLogic.AtlasLayout lay = curLayout;
        if ((known == null || known.isEmpty()) && (lay == null || lay.tiles.isEmpty())) {
            return Collections.emptySet();
        }
        Set<Integer> union = new HashSet<>();
        if (known != null) union.addAll(known);
        if (lay != null) {
            for (CastAtlasLogic.Tile t : lay.tiles) {
                if (t.winId > 0) union.add(t.winId);
            }
        }
        return union.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(union);
    }

    private void pruneExpiredPendingLaunchesLocked(long nowMs) {
        pendingWsLaunches.removeIf(p -> (nowMs - p.createdAtMs) > PENDING_LAUNCH_TTL_MS);
        fallbackConsumedLaunchByWinId.values().removeIf(
            p -> p == null || (nowMs - p.createdAtMs) > PENDING_LAUNCH_TTL_MS);
    }

    private void pruneWorkspaceForClosedWindow(int closedWinId) {
        if (closedWinId <= 0) return;
        synchronized (workspaceLock) {
            winWorkspaceByWinId.remove(closedWinId);
            explicitlyMovedWinIds.remove(closedWinId);
            fallbackConsumedLaunchByWinId.remove(closedWinId);
        }
    }

    private void clearWorkspaceState() {
        synchronized (workspaceLock) {
            winWorkspaceByWinId.clear();
            explicitlyMovedWinIds.clear();
            pendingWsLaunches.clear();
            fallbackConsumedLaunchByWinId.clear();
        }
        lastKnownOpenWinIds = Collections.emptySet();
    }

    private void clearPendingChooserLocked() {
        pendingChooserParentWinId = 0;
        pendingChooserInstId = "";
        pendingChooserAtMs = 0L;
        pendingChooserExistingWinIds = Collections.emptySet();
    }

    private void clearChooserParentState() {
        synchronized (chooserParentLock) {
            logicalParentByWinId.clear();
            clearPendingChooserLocked();
        }
    }

    private void pruneLogicalParentForClosedWindow(int closedWinId) {
        if (closedWinId <= 0) return;
        synchronized (chooserParentLock) {
            logicalParentByWinId.remove(closedWinId);
            logicalParentByWinId.values().removeIf(parentId -> parentId != null && parentId == closedWinId);
            if (pendingChooserParentWinId == closedWinId) {
                clearPendingChooserLocked();
            }
        }
    }

    private static boolean isNativeChooserAppId(String appId) {
        if (appId == null || appId.isEmpty()) return false;
        String lower = appId.toLowerCase(Locale.ROOT);
        return lower.contains("zenity") || lower.contains("kdialog");
    }

    private List<CastAtlasLogic.WindowSpec> snapshotWindowsOnMain() {
        List<WaylandServer.WindowSnapshot> raw = WaylandServer.listWindows(null);
        long nowMs = SystemClock.uptimeMillis();
        if (raw == null || raw.isEmpty()) {
            lastKnownOpenWinIds = Collections.emptySet();
            synchronized (chooserParentLock) {
                logicalParentByWinId.clear();
                if (pendingChooserParentWinId > 0) {
                    clearPendingChooserLocked();
                }
            }
            synchronized (workspaceLock) {
                winWorkspaceByWinId.clear();
                explicitlyMovedWinIds.clear();
                fallbackConsumedLaunchByWinId.clear();
                pruneExpiredPendingLaunchesLocked(nowMs);
            }
            return Collections.emptyList();
        }
        List<WaylandServer.WindowSnapshot> eligible = new ArrayList<>(raw.size());
        Set<Integer> openIds = new HashSet<>(raw.size() * 2);
        for (int i = 0; i < raw.size(); i++) {
            WaylandServer.WindowSnapshot w = raw.get(i);
            if (ExternalDisplayLogic.shouldExcludeWindowFromCast(
                    WaylandWindowRegistry.isExternallyHosted(w.winId))) {
                continue;
            }
            eligible.add(w);
            openIds.add(w.winId);
        }
        lastKnownOpenWinIds = openIds.isEmpty()
            ? Collections.emptySet()
            : Collections.unmodifiableSet(new HashSet<>(openIds));
        if (eligible.isEmpty()) {
            synchronized (chooserParentLock) {
                logicalParentByWinId.clear();
                if (pendingChooserParentWinId > 0) {
                    clearPendingChooserLocked();
                }
            }
            synchronized (workspaceLock) {
                winWorkspaceByWinId.clear();
                explicitlyMovedWinIds.clear();
                fallbackConsumedLaunchByWinId.clear();
                pruneExpiredPendingLaunchesLocked(nowMs);
            }
            return Collections.emptyList();
        }

        int curFocus;
        int focusedSessionWs;
        synchronized (inputLock) {
            curFocus = focusedWinId;
            focusedSessionWs = focusedSession != null ? focusedSession.getWorkspaceId() : 0;
        }

        int n = eligible.size();
        int[] effectiveParents = new int[n];
        Map<Integer, Integer> parentByWinId = new HashMap<>(n * 2);
        boolean chooserPending;
        synchronized (chooserParentLock) {
            logicalParentByWinId.entrySet().removeIf(
                e -> !openIds.contains(e.getKey()) || !openIds.contains(e.getValue()));
            if (pendingChooserParentWinId > 0
                    && (!openIds.contains(pendingChooserParentWinId)
                        || (nowMs - pendingChooserAtMs) > CHOOSER_PARENT_TTL_MS)) {
                clearPendingChooserLocked();
            }
            for (int i = 0; i < n; i++) {
                WaylandServer.WindowSnapshot w = eligible.get(i);
                int effectiveParentWinId = w.parentWinId;
                if (effectiveParentWinId == 0) {
                    Integer latched = logicalParentByWinId.get(w.winId);
                    if (latched != null && latched > 0) {
                        effectiveParentWinId = latched;
                    } else if (pendingChooserParentWinId > 0
                            && pendingChooserParentWinId != w.winId
                            && !pendingChooserExistingWinIds.contains(w.winId)
                            && openIds.contains(pendingChooserParentWinId)
                            && (nowMs - pendingChooserAtMs) <= CHOOSER_PARENT_TTL_MS
                            && (pendingChooserInstId.isEmpty() || w.instanceId.isEmpty()
                                || pendingChooserInstId.equals(w.instanceId))
                            && isNativeChooserAppId(w.appId)) {
                        effectiveParentWinId = pendingChooserParentWinId;
                        logicalParentByWinId.put(w.winId, effectiveParentWinId);
                        clearPendingChooserLocked();
                    }
                }
                effectiveParents[i] = effectiveParentWinId;
                parentByWinId.put(w.winId, effectiveParentWinId);
            }
            chooserPending = pendingChooserParentWinId > 0
                && (nowMs - pendingChooserAtMs) <= CHOOSER_PARENT_TTL_MS;
        }

        int fallbackWs = CastProtocolLogic.isValidWorkspaceId(focusedSessionWs)
            ? focusedSessionWs
            : CastProtocolLogic.DEFAULT_WORKSPACE;
        int[] resolvedWs = new int[n];
        synchronized (workspaceLock) {
            winWorkspaceByWinId.keySet().retainAll(openIds);
            explicitlyMovedWinIds.retainAll(openIds);
            fallbackConsumedLaunchByWinId.keySet().retainAll(openIds);
            pruneExpiredPendingLaunchesLocked(nowMs);

            /* Pass 1: preserve existing assignments and attribute brand-new top-level windows. */
            for (int i = 0; i < n; i++) {
                WaylandServer.WindowSnapshot w = eligible.get(i);
                if (winWorkspaceByWinId.containsKey(w.winId)) continue;
                if (effectiveParents[i] == 0) {
                    int exactKeyIdx = -1;
                    int hintIdx = -1;
                    for (int j = 0; j < pendingWsLaunches.size(); j++) {
                        PendingWsLaunch p = pendingWsLaunches.get(j);
                        if (p.existingWinIds.contains(w.winId)) continue;
                        if (!p.instId.isEmpty() && !w.instanceId.isEmpty()
                                && !p.instId.equals(w.instanceId)) {
                            continue;
                        }
                        if (!p.appKey.isEmpty() && w.appKey != null && p.appKey.equals(w.appKey)) {
                            exactKeyIdx = j;
                            break;
                        }
                        if (hintIdx < 0 && CastAtlasLogic.matchesLaunchHint(
                                p.appKey, p.appName, w.appId, w.title)) {
                            hintIdx = j;
                        }
                    }
                    int chosenIdx = exactKeyIdx >= 0 ? exactKeyIdx : hintIdx;
                    boolean usedFallback = false;
                    if (chosenIdx < 0 && !(chooserPending && (w.appId == null || w.appId.isEmpty()))) {
                        for (int j = pendingWsLaunches.size() - 1; j >= 0; j--) {
                            PendingWsLaunch p = pendingWsLaunches.get(j);
                            if (p.existingWinIds.contains(w.winId)) continue;
                            if (!p.instId.isEmpty() && !w.instanceId.isEmpty()
                                    && !p.instId.equals(w.instanceId)) {
                                continue;
                            }
                            if ((nowMs - p.createdAtMs) <= FALLBACK_LAUNCH_TTL_MS) {
                                chosenIdx = j;
                                usedFallback = true;
                                break;
                            }
                        }
                    }
                    if (chosenIdx >= 0) {
                        PendingWsLaunch chosen = pendingWsLaunches.remove(chosenIdx);
                        winWorkspaceByWinId.put(w.winId, chosen.targetWs);
                        if (usedFallback) {
                            fallbackConsumedLaunchByWinId.put(w.winId, chosen);
                        }
                    } else {
                        winWorkspaceByWinId.put(w.winId, fallbackWs);
                    }
                }
            }

            /* Pass 2: parent inheritance (new modals + late 2-step CB_OPEN->CB_PARENT / zenity appId). */
            for (int i = 0; i < n; i++) {
                WaylandServer.WindowSnapshot w = eligible.get(i);
                int pId = effectiveParents[i];
                if (pId > 0 && !explicitlyMovedWinIds.contains(w.winId)) {
                    int parentWs = CastAtlasLogic.resolveParentChainWorkspace(
                        w.winId, parentByWinId, winWorkspaceByWinId);
                    if (CastProtocolLogic.isValidWorkspaceId(parentWs)) {
                        winWorkspaceByWinId.put(w.winId, parentWs);
                        PendingWsLaunch restored = fallbackConsumedLaunchByWinId.remove(w.winId);
                        if (restored != null
                                && (nowMs - restored.createdAtMs) <= PENDING_LAUNCH_TTL_MS
                                && pendingWsLaunches.size() < MAX_PENDING_WS_LAUNCHES) {
                            pendingWsLaunches.add(restored);
                        }
                    } else if (!winWorkspaceByWinId.containsKey(w.winId)) {
                        winWorkspaceByWinId.put(w.winId, fallbackWs);
                    }
                } else if (!winWorkspaceByWinId.containsKey(w.winId)) {
                    winWorkspaceByWinId.put(w.winId, fallbackWs);
                }
            }

            for (int i = 0; i < n; i++) {
                Integer wsObj = winWorkspaceByWinId.get(eligible.get(i).winId);
                resolvedWs[i] = wsObj != null
                    ? CastProtocolLogic.normalizeWorkspaceId(wsObj.intValue())
                    : CastProtocolLogic.DEFAULT_WORKSPACE;
            }
        }

        List<CastAtlasLogic.WindowSpec> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            WaylandServer.WindowSnapshot w = eligible.get(i);
            boolean focused = (curFocus > 0) ? (w.winId == curFocus) : out.isEmpty();
            boolean ime = WaylandServer.isWindowImeActive(w.winId);
            boolean ptrLocked = WaylandServer.isWindowPointerLocked(w.winId);
            out.add(new CastAtlasLogic.WindowSpec(
                w.winId, w.title, w.appId, effectiveParents[i], focused, ime, ptrLocked, resolvedWs[i]));
        }
        return out;
    }

    private static int countUniqueWindows(List<CastAtlasLogic.WindowSpec> specs, int cap) {
        if (specs == null || specs.isEmpty()) return 0;
        Set<Integer> seen = new HashSet<>();
        for (CastAtlasLogic.WindowSpec w : specs) {
            if (w != null && w.winId > 0) {
                seen.add(w.winId);
                if (seen.size() >= cap) return cap;
            }
        }
        return seen.size();
    }

    private void dispatchWindowReconcileFromMain() {
        if (!running || !hasAnyLiveSession()) return;
        List<CastAtlasLogic.WindowSpec> specs = snapshotWindowsOnMain();
        try {
            ctrlExec.execute(() -> reconcileWindows(specs));
        } catch (Throwable ignored) {}
    }

    private void flushPendingResizesFromMain() {
        if (!running || !hasAnyLiveSession()) return;
        Map<Integer, PendingResize> batch;
        synchronized (resizeLock) {
            if (pendingResizes.isEmpty()) return;
            batch = new HashMap<>(pendingResizes);
            pendingResizes.clear();
        }
        List<CastAtlasLogic.WindowSpec> specs = snapshotWindowsOnMain();
        try {
            ctrlExec.execute(() -> {
                synchronized (encoderLock) {
                    List<CastAtlasLogic.ClientView> views = snapshotClientViews(snapshotActivatedSessions());
                    for (Map.Entry<Integer, PendingResize> e : batch.entrySet()) {
                        PendingResize r = e.getValue();
                        if (views.size() <= 1 || CastAtlasLogic.isResizeOwner(r.viewKey, e.getKey(), views)) {
                            atlasPlanner.setResizeRequest(e.getKey(), r.w, r.h, r.scale);
                        }
                    }
                }
                reconcileWindows(specs);
            });
        } catch (Throwable ignored) {}
    }

    private String resolveSharedProfileLocked(List<ClientSession> liveSessions) {
        List<List<String>> allProfiles = new ArrayList<>(liveSessions.size());
        for (ClientSession s : liveSessions) {
            allProfiles.add(s.supportedProfiles);
        }
        String codecPref = PrefsStore.getCastCodec(appCtx);
        String ideal = CastProtocolLogic.negotiateSharedProfile(allProfiles, hevcSupported, codecPref);
        if (ideal == null) ideal = CastProtocolLogic.PROFILE_ATLAS_H264;
        if (codec != null && curProfile != null) {
            if (CastProtocolLogic.PROFILE_ATLAS_HEVC.equals(curProfile)
                    && CastProtocolLogic.PROFILE_ATLAS_H264.equals(ideal)) {
                return CastProtocolLogic.PROFILE_ATLAS_H264;
            }
            if (CastProtocolLogic.PROFILE_ATLAS_H264.equals(curProfile)
                    && CastProtocolLogic.PROFILE_ATLAS_HEVC.equals(ideal)) {
                /* Keep H.264 while encoder stays open so remaining viewers are not disrupted. */
                return CastProtocolLogic.PROFILE_ATLAS_H264;
            }
            return curProfile;
        }
        return ideal;
    }

    private static CastAtlasLogic.ClientView resolveMasterView(
            List<CastAtlasLogic.WindowSpec> specs,
            List<CastAtlasLogic.ClientView> views,
            List<Integer> visibleIds) {
        if (views == null || views.isEmpty()) return null;
        CastAtlasLogic.ClientView top = views.get(0);
        for (int i = 1; i < views.size(); i++) {
            CastAtlasLogic.ClientView v = views.get(i);
            if (v.lastInteractSeq > top.lastInteractSeq) top = v;
        }
        if (visibleIds != null && visibleIds.size() == 1) {
            Map<Integer, CastAtlasLogic.ClientView> owners = CastAtlasLogic.resolveWindowOwners(specs, views);
            CastAtlasLogic.ClientView owner = owners.get(visibleIds.get(0));
            if (owner != null) return owner;
        }
        return top;
    }

    private CastAtlasLogic.AtlasLayout reconcileFanOutWithVerifiedCanvasLocked(
            List<CastAtlasLogic.ClientView> views, List<CastAtlasLogic.WindowSpec> specs,
            String activeProfile, boolean lockToCurrentCanvas) {
        boolean allow4k = PrefsStore.isCastAllow4k(appCtx);
        String codecStr = CastProtocolLogic.codecStringForProfile(activeProfile);
        CodecProbe probe = probeForProfile(activeProfile);
        atlasPlanner.setEncoderCaps(probe.caps);
        atlasPlanner.clearViewport();

        boolean anyVp = views.size() >= 2;
        if (!anyVp) {
            for (CastAtlasLogic.ClientView v : views) {
                if ((v.vw > 0 && v.vh > 0) || v.visibleReported
                        || v.workspaceId != CastProtocolLogic.DEFAULT_WORKSPACE) {
                    anyVp = true;
                    break;
                }
            }
        }
        viewportActive = anyVp;

        if (views.size() == 1) {
            CastAtlasLogic.ClientView single = views.get(0);
            if (single.vw <= 0 || single.vh <= 0) {
                cancelViewportReopenTimerLocked();
                int count = countUniqueWindows(specs, CastAtlasLogic.MAX_WINDOWS);
                int[] rawCanvas = CastAtlasLogic.canvasSizeForCount(count, allow4k);
                int[] safe = verifyEncoderSize(probe, rawCanvas[0], rawCanvas[1]);
                if (safe[0] != rawCanvas[0] || safe[1] != rawCanvas[1]) {
                    return atlasPlanner.reconcileFanOut(
                        specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, safe[0], safe[1]);
                }
                return atlasPlanner.reconcileFanOut(
                    specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k);
            }
            if (lockToCurrentCanvas && codec != null && curCanvasW > 0 && curCanvasH > 0) {
                return atlasPlanner.reconcileFanOut(
                    specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, curCanvasW, curCanvasH);
            }
            CastAtlasLogic.CanvasChoice rawTarget = CastAtlasLogic.computeAdaptiveCanvas(
                single.vw, single.vh, single.dpr, allow4k, probe.caps);
            int[] safe = verifyEncoderSize(probe, rawTarget.canvasW, rawTarget.canvasH);
            int targetW = safe[0];
            int targetH = safe[1];
            if (codec != null && curCanvasW > 0 && curCanvasH > 0) {
                long maxPx = allow4k ? CastAtlasLogic.MAX_PX_4K : CastAtlasLogic.MAX_PX_AUTO;
                boolean exceedsThermalCap = (long) curCanvasW * (long) curCanvasH > maxPx;
                boolean needReopen = exceedsThermalCap
                    || CastAtlasLogic.shouldReopenCanvas(curCanvasW, curCanvasH, targetW, targetH);
                if (!needReopen || (!exceedsThermalCap && viewportReopenPending)) {
                    return atlasPlanner.reconcileFanOut(
                        specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, curCanvasW, curCanvasH);
                }
            }
            if (targetW != rawTarget.canvasW || targetH != rawTarget.canvasH) {
                return atlasPlanner.reconcileFanOut(
                    specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, targetW, targetH);
            }
            return atlasPlanner.reconcileFanOut(
                specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k);
        }

        /* Multi-client fan-out (views.size() >= 2). */
        List<Integer> visibleIds = CastAtlasLogic.selectFanOutVisibleIds(specs, views);
        int visCount = visibleIds.size();
        CastAtlasLogic.ClientView masterView = resolveMasterView(specs, views, visibleIds);
        CastAtlasLogic.FanOutCanvasChoice choice = CastAtlasLogic.computeFanOutCanvas(
            views.size(), visCount, masterView, allow4k, CastAtlasLogic.DEFAULT_FPS, probe.caps);
        int[] safe = verifyEncoderSize(probe, choice.canvasW, choice.canvasH);
        int targetW = safe[0];
        int targetH = safe[1];

        if (choice.fixedAtlas || visCount == 0) {
            cancelViewportReopenTimerLocked();
            if (targetW != choice.canvasW || targetH != choice.canvasH) {
                return atlasPlanner.reconcileFanOut(
                    specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, targetW, targetH);
            }
            return atlasPlanner.reconcileFanOut(
                specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k);
        }

        /* N >= 2 && |V| == 1: adaptive canvas with hysteresis on masterView. */
        if (lockToCurrentCanvas && codec != null && curCanvasW > 0 && curCanvasH > 0) {
            return atlasPlanner.reconcileFanOut(
                specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, curCanvasW, curCanvasH);
        }
        if (codec != null && curCanvasW > 0 && curCanvasH > 0) {
            long maxPx = allow4k ? CastAtlasLogic.MAX_PX_4K : CastAtlasLogic.MAX_PX_AUTO;
            boolean exceedsThermalCap = (long) curCanvasW * (long) curCanvasH > maxPx;
            boolean needReopen = exceedsThermalCap
                || CastAtlasLogic.shouldReopenCanvas(curCanvasW, curCanvasH, targetW, targetH);
            if (!needReopen || (!exceedsThermalCap && viewportReopenPending)) {
                return atlasPlanner.reconcileFanOut(
                    specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, curCanvasW, curCanvasH);
            }
        }
        if (targetW != choice.canvasW || targetH != choice.canvasH) {
            return atlasPlanner.reconcileFanOut(
                specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k, targetW, targetH);
        }
        return atlasPlanner.reconcileFanOut(
            specs, views, codecStr, CastAtlasLogic.DEFAULT_FPS, allow4k);
    }

    private void activateSessionEncoder(ClientSession session, CastProtocolLogic.ControlMessage hello,
                                        List<CastAtlasLogic.WindowSpec> specs) {
        synchronized (encoderLock) {
            if (!isSessionActive(session)) return;
            session.seedFromHello(hello);
            if (snapshotActivatedSessions().isEmpty()) {
                cancelViewportReopenTimerLocked();
                atlasPlanner.reset();
            }
            reconcileAllLocked(specs, false, session);
        }
    }

    private void reconcileWindows(List<CastAtlasLogic.WindowSpec> specs) {
        synchronized (encoderLock) {
            if (!running || snapshotActivatedSessions().isEmpty()) return;
            reconcileAllLocked(specs, false, null);
        }
    }

    private void reconcileAllLocked(List<CastAtlasLogic.WindowSpec> specs,
                                    boolean lockToCurrentCanvas, ClientSession newJoiner) {
        if (pausedByDesktop) {
            if (newJoiner != null && isSessionActive(newJoiner)) {
                newJoiner.activated = true;
                newJoiner.queue.offerText(STREAM_PAUSED_DESKTOP_JSON);
            }
            return;
        }
        List<ClientSession> targetSessions = snapshotActivatedSessions();
        if (newJoiner != null) {
            if (!isSessionActive(newJoiner)) return;
            if (!targetSessions.contains(newJoiner)) {
                List<ClientSession> merged = new ArrayList<>(targetSessions.size() + 1);
                merged.addAll(targetSessions);
                merged.add(newJoiner);
                targetSessions = merged;
            }
        }
        if (targetSessions.isEmpty()) return;

        String activeProfile = resolveSharedProfileLocked(targetSessions);
        List<CastAtlasLogic.ClientView> views = snapshotClientViews(targetSessions);
        CastAtlasLogic.AtlasLayout prev = atlasPlanner.currentLayout();
        int prevEpoch = prev != null ? prev.epoch : 0;
        CastAtlasLogic.AtlasLayout next = reconcileFanOutWithVerifiedCanvasLocked(
            views, specs, activeProfile, lockToCurrentCanvas);
        syncLockedPointerWithLayout(next, false);

        boolean layoutChanged = (next.epoch != prevEpoch) || (curLayout == null);
        if (next.tiles.isEmpty() || !next.hasVisibleTiles()) {
            /* Defer MediaCodec & EGL sink startup until a visible window exists (zero idle power). */
            curLayout = next;
            cancelViewportReopenTimerLocked();
            if (codec != null) closeEncoderLocked();
            if (newJoiner != null && isSessionActive(newJoiner)) newJoiner.activated = true;
            String layoutJson = CastProtocolLogic.buildLayoutJson(next);
            if (layoutChanged) {
                for (ClientSession s : targetSessions) {
                    if (isSessionActive(s)) s.queue.offerText(layoutJson);
                }
            } else if (newJoiner != null && isSessionActive(newJoiner)) {
                newJoiner.queue.offerText(layoutJson);
            }
            applyStreamLayoutLocked(next);
            if (layoutChanged) notifyStatusListeners();
            return;
        }

        boolean needReopen = (codec == null)
            || !activeProfile.equals(curProfile)
            || next.canvasW != curCanvasW
            || next.canvasH != curCanvasH
            || next.fps != curFps;
        if (needReopen) {
            String layoutJson = CastProtocolLogic.buildLayoutJson(next);
            if (!openEncoderLocked(activeProfile, next.canvasW, next.canvasH, next.fps,
                    targetSessions, newJoiner, layoutJson)) {
                if (newJoiner != null && isSessionActive(newJoiner)) newJoiner.activated = true;
                curLayout = null;
                atlasPlanner.resetLayoutOnly();
                syncLockedPointerWithLayout(null, false);
                clearActiveStreamWindowsLocked();
                notifyStatusListeners();
                return;
            }
            curLayout = next;
            applyStreamLayoutLocked(next);
            if (codec != null) {
                requestSyncFrameLocked();
                WaylandServer.streamResubmitLastToken(sinkOwnerToken);
            }
            notifyStatusListeners();
            return;
        }

        /* Encoder stays open with unchanged codec/canvas/fps. */
        if (layoutChanged) {
            String layoutJson = CastProtocolLogic.buildLayoutJson(next);
            curLayout = next;
            for (ClientSession s : targetSessions) {
                if (isSessionActive(s)) s.queue.offerText(layoutJson);
            }
            if (prev != null && next.sameGeometry(prev)) {
                if (codec != null) {
                    WaylandServer.setStreamLayoutToken(sinkOwnerToken, next.epoch,
                        next.winIdsArray(), next.tileRectsArray(),
                        next.logicalSizesArray(), next.scales120Array());
                }
                if (newJoiner != null && isSessionActive(newJoiner)) {
                    primeNewJoinerConfigAndActivate(newJoiner);
                    if (codec != null) {
                        requestSyncFrameLocked();
                        WaylandServer.streamResubmitLastToken(sinkOwnerToken);
                    }
                }
                notifyStatusListeners();
                return;
            }
            if (newJoiner != null && isSessionActive(newJoiner)) {
                primeNewJoinerConfigAndActivate(newJoiner);
            }
            applyStreamLayoutLocked(next);
            if (codec != null) {
                requestSyncFrameLocked();
                WaylandServer.streamResubmitLastToken(sinkOwnerToken);
            }
            notifyStatusListeners();
            return;
        }

        curLayout = next;
        boolean parentChanged = false;
        if (prev != null) {
            for (CastAtlasLogic.Tile t : next.tiles) {
                CastAtlasLogic.Tile old = prev.findTile(t.winId);
                if (old != null && t.parentWinId != old.parentWinId) {
                    parentChanged = true;
                    break;
                }
            }
        }
        if (parentChanged) {
            String layoutJson = CastProtocolLogic.buildLayoutJson(next);
            for (ClientSession s : targetSessions) {
                if (isSessionActive(s)) s.queue.offerText(layoutJson);
            }
            if (newJoiner != null && isSessionActive(newJoiner)) {
                primeNewJoinerConfigAndActivate(newJoiner);
                if (codec != null) {
                    requestSyncFrameLocked();
                    WaylandServer.streamResubmitLastToken(sinkOwnerToken);
                }
            }
            return;
        }

        if (newJoiner != null && isSessionActive(newJoiner)) {
            newJoiner.queue.offerText(CastProtocolLogic.buildLayoutJson(next));
            primeNewJoinerConfigAndActivate(newJoiner);
            if (codec != null) {
                requestSyncFrameLocked();
                WaylandServer.streamResubmitLastToken(sinkOwnerToken);
            }
        }

        if (prev != null) {
            /* Emit lightweight win_meta without bumping layout.epoch. */
            for (CastAtlasLogic.Tile t : next.tiles) {
                CastAtlasLogic.Tile old = prev.findTile(t.winId);
                if (old == null) continue;
                boolean titleChanged = !t.title.equals(old.title);
                boolean imeChanged = t.imeActive != old.imeActive;
                boolean ptrLockChanged = t.ptrLocked != old.ptrLocked;
                if (titleChanged || imeChanged || ptrLockChanged) {
                    String metaJson = CastProtocolLogic.buildWinMetaJson(
                        t.winId,
                        titleChanged ? t.title : null,
                        imeChanged ? Boolean.valueOf(t.imeActive) : null,
                        ptrLockChanged ? Boolean.valueOf(t.ptrLocked) : null);
                    for (ClientSession s : targetSessions) {
                        if (s != newJoiner && isSessionActive(s)) {
                            s.queue.offerText(metaJson);
                        }
                    }
                }
            }
        }
    }

    private void primeNewJoinerConfigAndActivate(ClientSession newJoiner) {
        newJoiner.queue.markWaitingForKey();
        byte[] cfg1 = cachedConfig;
        if (cfg1 != null && cfg1.length > 0) {
            newJoiner.queue.offerSharedVideo(CastProtocolLogic.TYPE_CONFIG, 0,
                CastAtlasLogic.STREAM_ID_ATLAS, 0L, 0L, 0L, 0L, cfg1);
        }
        newJoiner.activated = true;
        /* Re-check volatile cachedConfig after volatile activated=true (Dekker barrier with drainLoop). */
        if (cfg1 == null) {
            byte[] cfg2 = cachedConfig;
            if (cfg2 != null && cfg2.length > 0) {
                newJoiner.queue.offerSharedVideo(CastProtocolLogic.TYPE_CONFIG, 0,
                    CastAtlasLogic.STREAM_ID_ATLAS, 0L, 0L, 0L, 0L, cfg2);
            }
        }
    }

    private void onAllClientsDisconnected() {
        List<Integer> toRestore;
        long leaseToRelease;
        long suspLeaseToRelease;
        synchronized (encoderLock) {
            synchronized (clientLock) {
                if (!sessions.isEmpty()) return;
            }
            cancelViewportReopenTimerLocked();
            toRestore = new ArrayList<>(streamingWinIds);
            closeEncoderLocked();
            leaseToRelease = arbiterLeaseId;
            suspLeaseToRelease = suspendedArbiterLeaseId;
            arbiterLeaseId = 0L;
            suspendedArbiterLeaseId = 0L;
            streamingWinIds.clear();
            curLayout = null;
            viewportActive = false;
            atlasPlanner.reset();
            WaylandWindowRegistry.clearStreamingWindows();
        }
        releaseArbiterLeasesOutsideLock(leaseToRelease, suspLeaseToRelease);
        clearChooserParentState();
        if (!hasAnyLiveSession()) {
            synchronized (workspaceLock) {
                if (!hasAnyLiveSession()) {
                    pendingWsLaunches.clear();
                    fallbackConsumedLaunchByWinId.clear();
                }
            }
        }
        cancelDelayedSyncTask();
        WaylandWindowRegistry.reattachLocalWindows(toRestore);
        cleanupPendingDropBatches(false);
    }

    private void applyStreamLayoutLocked(CastAtlasLogic.AtlasLayout layout) {
        Set<Integer> nextIds = new HashSet<>(layout.tiles.size());
        if (codec != null) {
            for (CastAtlasLogic.Tile t : layout.tiles) nextIds.add(t.winId);
        }
        List<Integer> removed = new ArrayList<>();
        for (int oldId : streamingWinIds) {
            if (!nextIds.contains(oldId)) removed.add(oldId);
        }
        streamingWinIds.clear();
        streamingWinIds.addAll(nextIds);
        WaylandWindowRegistry.setStreamingWindows(streamingWinIds);
        if (codec != null) {
            WaylandServer.setStreamLayoutToken(sinkOwnerToken, layout.epoch,
                layout.winIdsArray(), layout.tileRectsArray(),
                layout.logicalSizesArray(), layout.scales120Array());
            syncFocusWithLayout(layout);
            syncLockedPointerWithLayout(layout, true);
        }
        if (!removed.isEmpty()) {
            WaylandWindowRegistry.reattachLocalWindows(removed);
        }
    }

    private void clearActiveStreamWindowsLocked() {
        if (streamingWinIds.isEmpty()) return;
        List<Integer> removed = new ArrayList<>(streamingWinIds);
        streamingWinIds.clear();
        WaylandWindowRegistry.setStreamingWindows(streamingWinIds);
        WaylandWindowRegistry.reattachLocalWindows(removed);
    }

    private boolean openEncoderLocked(String profile, int w, int h, int fps,
                                      List<ClientSession> targetSessions,
                                      ClientSession newJoiner, String preLayoutJson) {
        if (pausedByDesktop) {
            return false;
        }
        SurfaceSinkArbiterLogic.AcquireResult leaseRes = SurfaceSinkArbiter.getInstance().acquire(
            SurfaceSinkArbiterLogic.OWNER_AQUICAST, arbiterLeaseId, false, arbiterCallbacks);
        if (!leaseRes.isGranted()) {
            logWarn("SurfaceSinkArbiter denied Aquicast sink lease: "
                + leaseRes.kind + " (blocking=" + SurfaceSinkArbiterLogic.ownerName(leaseRes.blockingOwner) + ")");
            return false;
        }
        arbiterLeaseId = leaseRes.leaseId;
        suspendedArbiterLeaseId = 0L;

        boolean hevc = CastProtocolLogic.isHevcProfile(profile);
        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        CodecProbe probe = probeForProfile(profile);
        int[] safe = verifyEncoderSize(probe, w, h);
        int encW = safe[0];
        int encH = safe[1];
        int bitrate = CastAtlasLogic.recommendedBitrate(encW, encH, hevc);

        MediaCodec oldMc = codec;
        Surface oldSurf = inputSurface;
        Thread oldDt = drainThread;

        MediaCodec newMc = null;
        Surface newSurf = null;
        try {
            try {
                newMc = MediaCodec.createEncoderByType(mime);
                configureEncoder(newMc, mime, encW, encH, fps, bitrate);
                newSurf = newMc.createInputSurface();
                newMc.start();
            } catch (Throwable firstErr) {
                releaseEncoderResources(null, newMc, newSurf);
                newMc = null;
                newSurf = null;
                if (oldMc == null) throw firstErr;
                logWarn("Concurrent encoder open failed (" + firstErr.getMessage()
                    + "); closing previous encoder and retrying");
                closeEncoderLocked();
                oldMc = null;
                oldSurf = null;
                oldDt = null;
                newMc = MediaCodec.createEncoderByType(mime);
                configureEncoder(newMc, mime, encW, encH, fps, bitrate);
                newSurf = newMc.createInputSurface();
                newMc.start();
            }

            /* Bump encoderGen so old drainThread exits before we swap the EGL sink. */
            long gen = ++encoderGen;
            /* Pass replaceToken=sinkOwnerToken to atomically swap our own EGL sink without touching other owners. */
            long newToken = WaylandServer.openStreamSinkEx(
                newSurf, null, encW, encH, fps, WaylandServer.SINK_MODE_ATLAS, sinkOwnerToken);
            if (newToken <= 0L) {
                throw new IOException("openStreamSinkEx failed for " + encW + "x" + encH + "@" + fps);
            }
            sinkOwnerToken = newToken;

            codec = newMc;
            inputSurface = newSurf;
            curProfile = profile;
            curCanvasW = encW;
            curCanvasH = encH;
            curFps = fps;
            cachedConfig = null;
            newMc = null;
            newSurf = null;

            /* Safe to stop/release old MediaCodec & Surface now that C sink detached old ANativeWindow. */
            releaseEncoderResources(oldDt, oldMc, oldSurf);
            oldDt = null;
            oldMc = null;
            oldSurf = null;

            /* Activate newJoiner & enqueue layout JSON strictly AFTER old drain exits and BEFORE new drainThread starts. */
            if (newJoiner != null && isSessionActive(newJoiner)) {
                newJoiner.activated = true;
            }
            if (preLayoutJson != null && targetSessions != null) {
                for (ClientSession s : targetSessions) {
                    if (isSessionActive(s)) {
                        s.queue.markWaitingForKey();
                        s.queue.offerText(preLayoutJson);
                    }
                }
            }

            final MediaCodec activeMc = codec;
            Thread dt = new Thread(() -> drainLoop(activeMc, gen), "Cast-EncDrain");
            dt.setDaemon(true);
            drainThread = dt;
            dt.start();
            logInfo("Encoder opened: " + profile + " " + encW + "x" + encH + "@" + fps + " br=" + bitrate);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to open encoder " + profile + " " + encW + "x" + encH, t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast",
                "Encoder open failed: " + t.getMessage());
            codec = null;
            inputSurface = null;
            drainThread = null;
            curProfile = null;
            curCanvasW = 0;
            curCanvasH = 0;
            curFps = 0;
            cachedConfig = null;
            long tok = sinkOwnerToken;
            sinkOwnerToken = 0L;
            if (tok > 0L) {
                WaylandServer.closeStreamSinkToken(tok, true);
            }
            releaseEncoderResources(oldDt, oldMc, oldSurf);
            releaseEncoderResources(null, newMc, newSurf);
            return false;
        }
    }

    private void closeEncoderLocked() {
        encoderGen++;
        MediaCodec mc = codec;
        Surface surf = inputSurface;
        Thread dt = drainThread;
        codec = null;
        inputSurface = null;
        drainThread = null;
        curProfile = null;
        curCanvasW = 0;
        curCanvasH = 0;
        curFps = 0;
        cachedConfig = null;
        /* Always close EGL/GLES stream sink BEFORE stopping MediaCodec or releasing inputSurface.
         * Keep arbiterLeaseId intact here so internal codec retries retain sink ownership. */
        long tok = sinkOwnerToken;
        sinkOwnerToken = 0L;
        if (tok > 0L) {
            WaylandServer.closeStreamSinkToken(tok, true);
        }
        releaseEncoderResources(dt, mc, surf);
    }

    private void pauseVideoStreamForLocalDesktopInternal(boolean releaseArbiterLease) {
        pausedByDesktop = true;
        if (!running) return;
        Runnable task = () -> {
            long leaseToRelease = 0L;
            synchronized (encoderLock) {
                if (!running || !pausedByDesktop) return;
                cancelViewportReopenTimerLocked();
                closeEncoderLocked();
                if (!streamingWinIds.isEmpty()) {
                    streamingWinIds.clear();
                    WaylandWindowRegistry.setStreamingWindows(streamingWinIds);
                }
                curLayout = null;
                viewportActive = false;
                atlasPlanner.reset();
                if (releaseArbiterLease) {
                    leaseToRelease = arbiterLeaseId;
                    arbiterLeaseId = 0L;
                } else if (arbiterLeaseId > 0L) {
                    suspendedArbiterLeaseId = arbiterLeaseId;
                    arbiterLeaseId = 0L;
                }
            }
            if (leaseToRelease > 0L) {
                SurfaceSinkArbiter.getInstance().release(leaseToRelease);
            }
            for (ClientSession s : snapshotLiveSessions()) {
                s.queue.offerText(STREAM_PAUSED_DESKTOP_JSON);
            }
            notifyStatusListeners();
            logInfo("Aquicast video stream paused for local desktop");
        };
        if (Thread.currentThread() == ctrlThread) {
            task.run();
            return;
        }
        try {
            Future<?> f = ctrlExec.submit(task);
            try {
                f.get(DESKTOP_PAUSE_SYNC_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    private void resumeVideoStreamFromLocalDesktopInternal(long resumedLeaseId) {
        if (!running) {
            if (resumedLeaseId > 0L) {
                SurfaceSinkArbiter.getInstance().release(resumedLeaseId);
            }
            return;
        }
        Runnable task = () -> {
            long unneededLease = 0L;
            boolean shouldReconcile = false;
            synchronized (encoderLock) {
                if (!running) {
                    unneededLease = resumedLeaseId;
                } else {
                    pausedByDesktop = false;
                    if (resumedLeaseId > 0L) {
                        arbiterLeaseId = resumedLeaseId;
                        if (suspendedArbiterLeaseId == resumedLeaseId) {
                            suspendedArbiterLeaseId = 0L;
                        }
                    }
                    curLayout = null;
                    atlasPlanner.reset();
                    if (hasAnyLiveSession()) {
                        shouldReconcile = true;
                    } else if (arbiterLeaseId > 0L) {
                        unneededLease = arbiterLeaseId;
                        arbiterLeaseId = 0L;
                    }
                }
            }
            if (unneededLease > 0L) {
                SurfaceSinkArbiter.getInstance().release(unneededLease);
            }
            if (shouldReconcile) {
                logInfo("Aquicast video stream resuming after local desktop release");
                WaylandServer.MAIN.post(this::dispatchWindowReconcileFromMain);
            }
            notifyStatusListeners();
        };
        if (Thread.currentThread() == ctrlThread) {
            task.run();
            return;
        }
        try {
            ctrlExec.execute(task);
        } catch (Throwable ignored) {
            if (resumedLeaseId > 0L) {
                SurfaceSinkArbiter.getInstance().release(resumedLeaseId);
            }
        }
    }

    private static void releaseArbiterLeasesOutsideLock(long activeLease, long suspendedLease) {
        if (activeLease > 0L) {
            SurfaceSinkArbiter.getInstance().release(activeLease);
        }
        if (suspendedLease > 0L && suspendedLease != activeLease) {
            SurfaceSinkArbiter.getInstance().release(suspendedLease);
        }
    }

    private static void releaseEncoderResources(Thread dt, MediaCodec mc, Surface surf) {
        if (dt != null) {
            try { dt.join(500); } catch (InterruptedException ignored) {}
        }
        if (mc != null) {
            try { mc.stop(); } catch (Throwable ignored) {}
            try { mc.release(); } catch (Throwable ignored) {}
        }
        if (surf != null) {
            try { surf.release(); } catch (Throwable ignored) {}
        }
    }

    private void requestSyncFrameLocked() {
        MediaCodec mc = codec;
        if (!running || mc == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            mc.setParameters(b);
        } catch (Throwable ignored) {}
    }

    private void cancelDelayedSyncTask() {
        synchronized (syncLock) {
            pendingDelayedSync = false;
            lastSyncReqMs = 0L;
        }
        WaylandServer.MAIN.removeCallbacks(delayedSyncTask);
    }

    private void requestSyncAndResubmitAsync() {
        requestSyncAndResubmitAsync(null);
    }

    private void requestSyncAndResubmitAsync(ClientSession explicitRequester) {
        if (!running) return;
        if (explicitRequester != null) {
            explicitRequester.needsConfigResync = true;
        }
        long nowMs = SystemClock.uptimeMillis();
        boolean dispatchNow = false;
        long scheduleDelayMs = -1L;
        synchronized (syncLock) {
            long elapsed = (lastSyncReqMs > 0L && nowMs >= lastSyncReqMs)
                ? (nowMs - lastSyncReqMs)
                : SYNC_COOLDOWN_MS;
            if (elapsed >= SYNC_COOLDOWN_MS) {
                lastSyncReqMs = nowMs;
                pendingDelayedSync = false;
                dispatchNow = true;
            } else if (!pendingDelayedSync) {
                pendingDelayedSync = true;
                scheduleDelayMs = Math.max(1L, SYNC_COOLDOWN_MS - elapsed);
            }
        }
        if (dispatchNow) {
            WaylandServer.MAIN.removeCallbacks(delayedSyncTask);
            try {
                ctrlExec.execute(() -> {
                    synchronized (encoderLock) {
                        if (!running || pausedByDesktop || codec == null) return;
                        byte[] cfg = cachedConfig;
                        for (ClientSession s : sessionSnapshot) {
                            if (!s.alive || !s.registered || !s.activated) continue;
                            boolean wantsResync = s.needsConfigResync;
                            if (wantsResync || s.queue.isWaitingForKey()) {
                                if (wantsResync) s.needsConfigResync = false;
                                if (cfg != null && cfg.length > 0) {
                                    s.queue.offerSharedVideo(CastProtocolLogic.TYPE_CONFIG, 0,
                                        CastAtlasLogic.STREAM_ID_ATLAS, 0L, 0L, 0L, 0L, cfg);
                                }
                            }
                        }
                        requestSyncFrameLocked();
                        WaylandServer.streamResubmitLastToken(sinkOwnerToken);
                    }
                });
            } catch (Throwable ignored) {}
        } else if (scheduleDelayMs > 0L) {
            WaylandServer.MAIN.postDelayed(delayedSyncTask, scheduleDelayMs);
        }
    }

    private void drainLoop(MediaCodec mc, long gen) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] tmp = new byte[65536];
        long[] meta = new long[2];

        while (running && gen == encoderGen) {
            int idx;
            try {
                idx = mc.dequeueOutputBuffer(info, 20_000L);
            } catch (IllegalStateException e) {
                if (running && gen == encoderGen) logWarn("Encoder dequeue aborted: " + e.getMessage());
                break;
            }
            if (idx >= 0) {
                long encDoneUs = System.nanoTime() / 1000L;
                int size = info.size;
                int flags = info.flags;
                long ptsUs = info.presentationTimeUs;
                if (size > 0) {
                    if (size > tmp.length) tmp = new byte[Math.max(size, tmp.length * 2)];
                    ByteBuffer bb = mc.getOutputBuffer(idx);
                    if (bb != null) {
                        bb.position(info.offset);
                        bb.limit(info.offset + size);
                        bb.get(tmp, 0, size);
                    } else {
                        size = 0;
                    }
                }
                try {
                    mc.releaseOutputBuffer(idx, false);
                } catch (IllegalStateException ignored) {
                    break;
                }
                if (size > 0 && gen == encoderGen) {
                    boolean isConfig = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (isConfig) {
                        byte[] cfg = Arrays.copyOf(tmp, size);
                        if (cfg.length <= 4096) cachedConfig = cfg;
                        /* Load sessionSnapshot strictly AFTER volatile cachedConfig write (Dekker barrier). */
                        ClientSession[] snap = sessionSnapshot;
                        for (ClientSession s : snap) {
                            if (s.alive && s.registered && s.activated) {
                                s.queue.offerSharedVideo(CastProtocolLogic.TYPE_CONFIG, 0,
                                    CastAtlasLogic.STREAM_ID_ATLAS, 0L, 0L, 0L, 0L, cfg);
                            }
                        }
                    } else {
                        encodedFrames.incrementAndGet();
                        long seq = streamSeq.incrementAndGet();
                        CastAtlasLogic.AtlasLayout lay = curLayout;
                        long epoch = lay != null ? lay.epoch : 0L;
                        long submitUs = ptsUs;
                        if (WaylandServer.lookupStreamFrameMetaToken(sinkOwnerToken, ptsUs, meta)) {
                            if (meta[0] > 0L) epoch = meta[0];
                            if (meta[1] > 0L) submitUs = meta[1];
                        }
                        long latUs = encDoneUs - submitUs;
                        if (latUs < 0L || latUs >= 5_000_000L) latUs = 0L;
                        lastEncLatUs = latUs;
                        ClientSession[] snap = sessionSnapshot;
                        if (snap.length > 0) {
                            byte[] payload = Arrays.copyOf(tmp, size);
                            int type = isKey ? CastProtocolLogic.TYPE_KEY : CastProtocolLogic.TYPE_DELTA;
                            boolean anyNeedSync = false;
                            for (ClientSession s : snap) {
                                if (s.alive && s.registered && s.activated) {
                                    CastProtocolLogic.OfferResult res = s.queue.offerSharedVideo(
                                        type, 0, CastAtlasLogic.STREAM_ID_ATLAS,
                                        seq, epoch, latUs, ptsUs, payload);
                                    if (res.requestSync) anyNeedSync = true;
                                }
                            }
                            if (anyNeedSync) {
                                requestSyncAndResubmitAsync();
                            }
                        }
                    }
                }
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && gen == encoderGen) {
                try {
                    captureCsdFromFormat(mc.getOutputFormat());
                } catch (Throwable ignored) {}
            }
        }
    }

    private void captureCsdFromFormat(MediaFormat fmt) {
        if (fmt == null) return;
        ByteBuffer csd0 = fmt.getByteBuffer("csd-0");
        ByteBuffer csd1 = fmt.getByteBuffer("csd-1");
        if (csd0 == null && csd1 == null) return;
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        appendByteBuffer(baos, csd0);
        appendByteBuffer(baos, csd1);
        byte[] cfg = baos.toByteArray();
        if (cfg.length > 0 && cfg.length <= 4096 && cachedConfig == null) {
            cachedConfig = cfg;
            for (ClientSession s : sessionSnapshot) {
                if (s.alive && s.registered && s.activated) {
                    s.queue.offerSharedVideo(CastProtocolLogic.TYPE_CONFIG, 0,
                        CastAtlasLogic.STREAM_ID_ATLAS, 0L, 0L, 0L, 0L, cfg);
                }
            }
        }
    }

    private static void appendByteBuffer(ByteArrayOutputStream baos, ByteBuffer bb) {
        if (bb == null) return;
        ByteBuffer dup = bb.duplicate();
        byte[] b = new byte[dup.remaining()];
        dup.get(b);
        baos.write(b, 0, b.length);
    }

    private static void configureEncoder(MediaCodec mc, String mime, int w, int h, int fps, int bitrate) {
        RuntimeException last = null;
        for (int tier = 0; tier < 3; tier++) {
            MediaFormat fmt = MediaFormat.createVideoFormat(mime, w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            if (tier <= 1) {
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            }
            if (tier == 0) {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                if (Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
                }
            }
            try {
                mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return;
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw last;
    }

    private CodecProbe probeForProfile(String profile) {
        return CastProtocolLogic.isHevcProfile(profile) ? hevcProbe : avcProbe;
    }

    private static CodecProbe probeHardwareEncoder(String mime) {
        CodecProbe fallback = null;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder() || !info.isHardwareAccelerated()) continue;
                String matchedType = null;
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) {
                        matchedType = type;
                        break;
                    }
                }
                if (matchedType == null) continue;
                MediaCodecInfo.CodecCapabilities cc = null;
                MediaCodecInfo.VideoCapabilities vc = null;
                try {
                    cc = info.getCapabilitiesForType(matchedType);
                    vc = cc != null ? cc.getVideoCapabilities() : null;
                } catch (Throwable ignored) {}
                CastAtlasLogic.EncoderCaps caps = CastAtlasLogic.DEFAULT_CAPS;
                if (vc != null) {
                    Range<Integer> wr = vc.getSupportedWidths();
                    Range<Integer> hr = vc.getSupportedHeights();
                    int minW = wr != null ? wr.getLower() : CastAtlasLogic.DEFAULT_CAPS.minW;
                    int maxW = wr != null ? wr.getUpper() : CastAtlasLogic.DEFAULT_CAPS.maxW;
                    int minH = hr != null ? hr.getLower() : CastAtlasLogic.DEFAULT_CAPS.minH;
                    int maxH = hr != null ? hr.getUpper() : CastAtlasLogic.DEFAULT_CAPS.maxH;
                    int alignW = Math.max(16, vc.getWidthAlignment());
                    int alignH = Math.max(16, vc.getHeightAlignment());
                    caps = new CastAtlasLogic.EncoderCaps(minW, maxW, minH, maxH, alignW, alignH);
                }
                CodecProbe probe = new CodecProbe(true, caps, vc);
                boolean hasSurface = supportsSurfaceFormat(cc);
                boolean isAlias = info.isAlias();
                if (!isAlias && hasSurface && vc != null) return probe;
                if (fallback == null || (hasSurface && fallback.videoCaps == null)) {
                    fallback = probe;
                }
            }
        } catch (Throwable ignored) {}
        return fallback != null ? fallback : new CodecProbe(false, CastAtlasLogic.DEFAULT_CAPS, null);
    }

    private static boolean supportsSurfaceFormat(MediaCodecInfo.CodecCapabilities cc) {
        if (cc == null || cc.colorFormats == null) return false;
        for (int fmt : cc.colorFormats) {
            if (fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
        }
        return false;
    }

    private static boolean isSizeSupportedSafe(MediaCodecInfo.VideoCapabilities vc, int w, int h) {
        if (vc == null || w <= 0 || h <= 0) return false;
        try {
            return vc.isSizeSupported(w, h);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int alignDown(int v, int step) {
        int s = Math.max(16, step);
        return (v / s) * s;
    }

    private static int alignUp(int v, int step) {
        int s = Math.max(16, step);
        return ((v + s - 1) / s) * s;
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int[] verifyEncoderSize(CodecProbe probe, int w, int h) {
        if (probe == null || probe.videoCaps == null || w <= 0 || h <= 0) {
            return new int[]{w, h};
        }
        MediaCodecInfo.VideoCapabilities vc = probe.videoCaps;
        if (isSizeSupportedSafe(vc, w, h)) {
            return new int[]{w, h};
        }
        CastAtlasLogic.EncoderCaps c = probe.caps;
        int stepW = Math.max(16, c.alignW);
        int stepH = Math.max(16, c.alignH);
        int minW = alignUp(c.minW, stepW);
        int maxW = alignDown(c.maxW, stepW);
        if (maxW < minW) maxW = minW;
        int minH = alignUp(c.minH, stepH);
        int maxH = alignDown(c.maxH, stepH);
        if (maxH < minH) maxH = minH;

        /* Prefer proportional downscaling first so portrait/ultrawide aspect ratios are preserved. */
        double[] scales = {0.9, 0.8, 0.75, 0.65, 0.5};
        for (double k : scales) {
            int sw = clampInt(alignDown((int) Math.floor(w * k), stepW), minW, maxW);
            int sh = clampInt(alignDown((int) Math.floor(h * k), stepH), minH, maxH);
            if (isSizeSupportedSafe(vc, sw, sh)) {
                logWarn("Scaled unsupported encoder size " + w + "x" + h + " -> " + sw + "x" + sh);
                return new int[]{sw, sh};
            }
        }

        int cw = clampInt(alignDown(w, stepW), minW, maxW);
        try {
            Range<Integer> hForW = vc.getSupportedHeightsFor(cw);
            if (hForW != null) {
                int loH = alignUp(hForW.getLower(), stepH);
                int hiH = alignDown(hForW.getUpper(), stepH);
                if (loH <= hiH) {
                    int ch = clampInt(alignDown(h, stepH), loH, hiH);
                    if (isSizeSupportedSafe(vc, cw, ch)) {
                        logWarn("Adjusted unsupported encoder size " + w + "x" + h + " -> " + cw + "x" + ch);
                        return new int[]{cw, ch};
                    }
                }
            }
        } catch (Throwable ignored) {}

        int[][] standard = {{1920, 1080}, {1280, 720}, {640, 480}};
        for (int[] std : standard) {
            if (isSizeSupportedSafe(vc, std[0], std[1])) {
                logWarn("Fallback unsupported encoder size " + w + "x" + h + " -> " + std[0] + "x" + std[1]);
                return std;
            }
        }
        return new int[]{w, h};
    }

    /* ======================== HTTP / WS WIRE HELPERS ======================== */

    private void serveViewerHtml(OutputStream out) throws IOException {
        byte[] html = CastWebStore.readInstalledHtml(appCtx);
        if (html == null) {
            html = CastWebLogic.buildSetupFallbackHtml(I18n.isChinese(), boundPort, lanHttpActive);
        }
        sendHttp(out, 200, "text/html; charset=utf-8", html, true);
    }

    private static void sendHeaderError(OutputStream out, boolean json, int code, String msg) throws IOException {
        if (json) {
            sendJson(out, code, CastProtocolLogic.buildHttpErrorJson(msg));
        } else {
            sendHttp(out, code, "text/plain", msg.getBytes(StandardCharsets.UTF_8), false);
        }
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        sendJson(out, code, json, null);
    }

    private static void sendJson(OutputStream out, int code, String json, String allowHeader) throws IOException {
        sendHttp(out, code, JSON_MIME, json.getBytes(StandardCharsets.UTF_8), false, allowHeader);
    }

    private static void sendHttp(OutputStream out, int code, String mime, byte[] body, boolean withCsp)
            throws IOException {
        sendHttp(out, code, mime, body, withCsp, null);
    }

    private static void sendHttp(OutputStream out, int code, String mime, byte[] body,
                                 boolean withCsp, String allowHeader) throws IOException {
        String status = CastProtocolLogic.httpReasonPhrase(code);
        StringBuilder hdr = new StringBuilder(256);
        hdr.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n")
           .append("Content-Type: ").append(mime).append("\r\n")
           .append("Content-Length: ").append(body.length).append("\r\n")
           .append("Cache-Control: no-store\r\n")
           .append("X-Content-Type-Options: nosniff\r\n");
        if (allowHeader != null && !allowHeader.isEmpty()) {
            hdr.append("Allow: ").append(allowHeader).append("\r\n");
        }
        if (withCsp) hdr.append("Content-Security-Policy: ").append(CSP_HEADER).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void writeDirectErrorAndClose(OutputStream out, int code, String msg) {
        try {
            byte[] err = CastProtocolLogic.buildErrorJson(code, msg).getBytes(StandardCharsets.UTF_8);
            out.write(CastProtocolLogic.encodeWsFrameHeader(0x81, err.length));
            out.write(err);
            byte[] cls = CastProtocolLogic.encodeWsClosePayload(code, msg);
            out.write(CastProtocolLogic.encodeWsFrameHeader(0x88, cls.length));
            out.write(cls);
            out.flush();
        } catch (IOException ignored) {}
    }

    private static WsFrame readWsFrame(InputStream in, int maxPayloadBytes) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0f;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7f;
        if (len == 126) {
            int hi = in.read(), lo = in.read();
            if (hi < 0 || lo < 0) return null;
            len = ((hi & 0xff) << 8) | (lo & 0xff);
        } else if (len == 127) {
            len = 0L;
            for (int i = 0; i < 8; i++) {
                int v = in.read();
                if (v < 0) return null;
                len = (len << 8) | (v & 0xff);
            }
        }
        if (len < 0L || len > maxPayloadBytes) return null;
        byte[] mask = new byte[4];
        if (masked && !readExact(in, mask, 4)) return null;
        byte[] payload = new byte[(int) len];
        if (len > 0 && !readExact(in, payload, (int) len)) return null;
        if (masked) {
            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        }
        return new WsFrame(fin, opcode, payload);
    }

    private String buildLanUrl() {
        if (!running || !lanHttpActive) return null;
        String ip = cachedLanIp;
        return (ip != null && !ip.isEmpty()) ? ("http://" + ip + ":" + boundPort + "/#token=" + token) : null;
    }

    private void refreshCachedLanIpAsync() {
        if (!running || !lanHttpActive) return;
        try {
            ctrlExec.execute(() -> {
                if (!running || !lanHttpActive) return;
                String fresh = detectBestLanIpv4();
                String prev = cachedLanIp;
                if ((fresh == null && prev != null) || (fresh != null && !fresh.equals(prev))) {
                    cachedLanIp = fresh;
                    notifyStatusListeners();
                }
            });
        } catch (Throwable ignored) {}
    }

    private static String extractPeerIp(Socket sock) {
        if (sock == null) return "";
        InetAddress addr = sock.getInetAddress();
        return addr != null ? CastProtocolLogic.normalizePeerAddress(addr.getHostAddress()) : "";
    }

    private static String detectBestLanIpv4() {
        List<String> ifacesOut = new ArrayList<>();
        List<String> candidates = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                try {
                    if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                    String niName = ni.getName();
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String hostAddr = addr.getHostAddress();
                            if (hostAddr != null && !hostAddr.isEmpty()) {
                                ifacesOut.add(niName != null ? niName : "");
                                candidates.add(hostAddr);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            return null;
        }
        return CastProtocolLogic.selectBestLanInterfaceIpv4(ifacesOut, candidates);
    }

    private static ServerSocket bindServer(int port, boolean allowLanHttp) throws IOException {
        InetAddress addr = InetAddress.getByName(allowLanHttp ? "0.0.0.0" : "127.0.0.1");
        if (port > 0) {
            try {
                return new ServerSocket(port, 8, addr);
            } catch (IOException busy) {
                logWarn("Port " + port + " busy (" + busy.getMessage() + "); using ephemeral port");
            }
        }
        return new ServerSocket(0, 8, addr);
    }

    private static String generateHex(int numBytes) {
        byte[] rnd = new byte[numBytes];
        SECURE_RANDOM.nextBytes(rnd);
        StringBuilder sb = new StringBuilder(numBytes * 2);
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static String readHttpLine(Socket sock, InputStream in, int[] remainingBlockBytes, long deadlineNs)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int rawLineBytes = 0;
        while (true) {
            if (in.available() == 0) {
                applyRemainingTimeout(sock, deadlineNs, CastProtocolLogic.HEADER_PHASE_TIMEOUT_MS);
            }
            int b = in.read();
            if (b < 0) break;
            if (++rawLineBytes > CastProtocolLogic.MAX_HTTP_LINE_BYTES) {
                throw new BadHttpHeaderException("Header line too long");
            }
            if (--remainingBlockBytes[0] < 0) {
                throw new BadHttpHeaderException("Header block too large");
            }
            if (b == 0) {
                throw new BadHttpHeaderException("NUL byte in HTTP header");
            }
            if (b == '\r') {
                if (in.available() == 0) {
                    applyRemainingTimeout(sock, deadlineNs, CastProtocolLogic.HEADER_PHASE_TIMEOUT_MS);
                }
                int next = in.read();
                if (next != '\n') {
                    throw new BadHttpHeaderException("Bare CR in HTTP header");
                }
                if (++rawLineBytes > CastProtocolLogic.MAX_HTTP_LINE_BYTES) {
                    throw new BadHttpHeaderException("Header line too long");
                }
                if (--remainingBlockBytes[0] < 0) {
                    throw new BadHttpHeaderException("Header block too large");
                }
                return baos.toString("UTF-8");
            }
            if (b == '\n') {
                return baos.toString("UTF-8");
            }
            baos.write(b);
        }
        if (rawLineBytes == 0) return null;
        throw new IOException("Premature EOF in HTTP header");
    }

    private static boolean readExact(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void logInfo(String msg) {
        Log.i(TAG, msg);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast", msg);
    }

    private static void logWarn(String msg) {
        Log.w(TAG, msg);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast", msg);
    }
}
