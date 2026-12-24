package today.honkai.oronix.display;

/**
 * Pure-JVM bitfield unpacking, FPS tracking, effective render-path resolution,
 * and badge formatting for the real-time Wayland GPU/FPS performance HUD.
 */
public final class HudLogic {
    public static final String POS_TOP_END = "top_end";
    public static final String POS_TOP_START = "top_start";

    static final int MODE_NONE = 0;
    static final int MODE_DMABUF = 1;
    static final int MODE_SC_SHM = 2;

    static final long FRAME_MASK = 0xFFFFFFL;
    static final int TOP_FRAMES_SHIFT = 0;
    static final int SUB_FRAMES_SHIFT = 24;
    static final int TOP_MODE_SHIFT = 48;
    static final int SUB_MODE_SHIFT = 50;

    static final long FLAG_GPU_AVAILABLE  = 1L << 52;
    static final long FLAG_UBWC           = 1L << 53;
    static final long FLAG_SYNC_FD_CAP    = 1L << 54;
    static final long FLAG_SYNC_EXPORT_OK = 1L << 55;
    static final long FLAG_SYNC_POLL_FB   = 1L << 56;
    static final long FLAG_HAS_SC         = 1L << 57;
    static final long FLAG_SUB_ACTIVE     = 1L << 58;
    static final int DRIVER_MODE_SHIFT    = 59;
    static final long DRIVER_MODE_MASK    = 7L;
    static final long FLAG_VALID          = 1L << 62;

    static final int DRIVER_MODE_NONE     = 0;
    static final int DRIVER_MODE_TURNIP   = 1;
    static final int DRIVER_MODE_PANVK    = 2;
    static final int DRIVER_MODE_SYSVK    = 3;
    static final int DRIVER_MODE_EXT_AHB  = 4;
    static final int DRIVER_MODE_ICD_EXT  = 5;

    static final long MIN_SAMPLE_DT_MS = 100L;
    static final long MAX_SAMPLE_DT_MS = 5000L;

    static final int TONE_GPU_FAST = 0;
    static final int TONE_GPU_WARN = 1;
    static final int TONE_SHM      = 2;

    private HudLogic() {}

    public static String normalizePosition(String raw) {
        if (POS_TOP_START.equals(raw)) return POS_TOP_START;
        return POS_TOP_END;
    }

    static boolean isValid(long packed) {
        return packed > 0L && (packed & FLAG_VALID) != 0L;
    }

    static int topFrames(long packed) {
        return (int) ((packed >>> TOP_FRAMES_SHIFT) & FRAME_MASK);
    }

    static int subFrames(long packed) {
        return (int) ((packed >>> SUB_FRAMES_SHIFT) & FRAME_MASK);
    }

    static int topMode(long packed) {
        return (int) ((packed >>> TOP_MODE_SHIFT) & 3L);
    }

    static int subMode(long packed) {
        return (int) ((packed >>> SUB_MODE_SHIFT) & 3L);
    }

    static boolean hasFlag(long packed, long flag) {
        return (packed & flag) != 0L;
    }

    static int driverMode(long packed) {
        return (int) ((packed >>> DRIVER_MODE_SHIFT) & DRIVER_MODE_MASK);
    }

    static long packDriverMode(int mode) {
        return ((long) (mode & 7)) << DRIVER_MODE_SHIFT;
    }

    static String driverLabel(int driverMode, boolean gpuAvailable) {
        if (!gpuAvailable) return "wl_shm";
        switch (driverMode) {
            case DRIVER_MODE_TURNIP: return "Turnip";
            case DRIVER_MODE_PANVK: return "PanVK";
            case DRIVER_MODE_SYSVK: return "Vulkan";
            case DRIVER_MODE_EXT_AHB: return "Venus";
            case DRIVER_MODE_ICD_EXT: return "ICD";
            case DRIVER_MODE_NONE:
            default:
                return "Turnip";
        }
    }

    static long delta24(int cur, int prev) {
        return ((long) cur - (long) prev) & FRAME_MASK;
    }

    static long pack(int topFrames, int subFrames, int topMode, int subMode, long flags) {
        return (((long) topFrames & FRAME_MASK) << TOP_FRAMES_SHIFT)
            | (((long) subFrames & FRAME_MASK) << SUB_FRAMES_SHIFT)
            | (((long) (topMode & 3)) << TOP_MODE_SHIFT)
            | (((long) (subMode & 3)) << SUB_MODE_SHIFT)
            | (flags & ~(1L << 63))
            | FLAG_VALID;
    }

    static int resolveActiveMode(long dTop, long dSub, int topMode, int subMode) {
        if (dSub > 0L && (dSub > dTop || (subMode == MODE_DMABUF && topMode != MODE_DMABUF))) {
            return subMode != MODE_NONE ? subMode : topMode;
        }
        if (dTop > 0L && topMode != MODE_NONE) {
            return topMode;
        }
        if (dSub > 0L && subMode != MODE_NONE) {
            return subMode;
        }
        return topMode != MODE_NONE ? topMode : subMode;
    }

    static int resolveIdleMode(int lastActiveMode, int topMode, int subMode) {
        if (lastActiveMode != MODE_NONE) return lastActiveMode;
        if (subMode == MODE_DMABUF) return MODE_DMABUF;
        if (topMode != MODE_NONE) return topMode;
        if (subMode != MODE_NONE) return subMode;
        return MODE_NONE;
    }

    static int classifyTone(int effectiveMode, boolean gpuAvailable,
                            boolean syncFdCap, boolean syncPollFallback) {
        if (effectiveMode == MODE_DMABUF) {
            return (syncFdCap && !syncPollFallback) ? TONE_GPU_FAST : TONE_GPU_WARN;
        }
        if (effectiveMode == MODE_SC_SHM) {
            return TONE_SHM;
        }
        if (gpuAvailable) {
            return (syncFdCap && !syncPollFallback) ? TONE_GPU_FAST : TONE_GPU_WARN;
        }
        return TONE_SHM;
    }

    static final class Sample {
        final int fps;
        final int effectiveMode;
        final boolean gpuAvailable;
        final boolean hasUbwc;
        final boolean syncFdCap;
        final boolean syncExportOk;
        final boolean syncPollFallback;
        final boolean hasSc;
        final boolean subActive;
        final boolean idle;
        final int tone;
        final int driverMode;

        Sample(int fps, int effectiveMode, boolean gpuAvailable, boolean hasUbwc,
               boolean syncFdCap, boolean syncExportOk, boolean syncPollFallback,
               boolean hasSc, boolean subActive, boolean idle, int tone) {
            this(fps, effectiveMode, gpuAvailable, hasUbwc, syncFdCap, syncExportOk,
                syncPollFallback, hasSc, subActive, idle, tone, DRIVER_MODE_NONE);
        }

        Sample(int fps, int effectiveMode, boolean gpuAvailable, boolean hasUbwc,
               boolean syncFdCap, boolean syncExportOk, boolean syncPollFallback,
               boolean hasSc, boolean subActive, boolean idle, int tone, int driverMode) {
            this.fps = fps;
            this.effectiveMode = effectiveMode;
            this.gpuAvailable = gpuAvailable;
            this.hasUbwc = hasUbwc;
            this.syncFdCap = syncFdCap;
            this.syncExportOk = syncExportOk;
            this.syncPollFallback = syncPollFallback;
            this.hasSc = hasSc;
            this.subActive = subActive;
            this.idle = idle;
            this.tone = tone;
            this.driverMode = driverMode & 7;
        }
    }

    static String formatBadge(Sample s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(32);
        String drv = driverLabel(s.driverMode, s.gpuAvailable);
        if (s.effectiveMode == MODE_DMABUF) {
            sb.append(drv).append(" · dmabuf");
            if (s.syncPollFallback) {
                sb.append(" (poll)");
            } else if (!s.syncFdCap) {
                sb.append(" (sync)");
            }
        } else if (s.effectiveMode == MODE_SC_SHM) {
            sb.append(s.gpuAvailable ? (drv + " · shm") : "wl_shm");
        } else {
            sb.append(s.gpuAvailable ? drv : "wl_shm");
        }
        sb.append(" · ");
        if (s.fps < 0) {
            sb.append("--");
        } else {
            sb.append(s.fps);
        }
        sb.append(" FPS");
        return sb.toString();
    }

    static final class Tracker {
        private boolean hasBaseline;
        private int lastTopFrames;
        private int lastSubFrames;
        private long lastSampleMs;
        private double smoothedFps;
        private int lastActiveMode = MODE_NONE;

        void reset() {
            hasBaseline = false;
            lastTopFrames = 0;
            lastSubFrames = 0;
            lastSampleMs = 0L;
            smoothedFps = 0.0;
            lastActiveMode = MODE_NONE;
        }

        Sample sample(long packed, long nowMs) {
            if (packed < 0L) return null;
            if (!isValid(packed)) {
                reset();
                return null;
            }
            int curTop = topFrames(packed);
            int curSub = subFrames(packed);
            int tMode = topMode(packed);
            int sMode = subMode(packed);

            if (!hasBaseline) {
                hasBaseline = true;
                lastTopFrames = curTop;
                lastSubFrames = curSub;
                lastSampleMs = nowMs;
                smoothedFps = 0.0;
                int effMode = resolveIdleMode(lastActiveMode, tMode, sMode);
                if (effMode != MODE_NONE) lastActiveMode = effMode;
                return buildSample(-1, effMode, packed, true);
            }

            long dtMs = nowMs - lastSampleMs;
            if (dtMs < MIN_SAMPLE_DT_MS) {
                return null;
            }
            if (dtMs > MAX_SAMPLE_DT_MS) {
                lastTopFrames = curTop;
                lastSubFrames = curSub;
                lastSampleMs = nowMs;
                smoothedFps = 0.0;
                int effMode = resolveIdleMode(lastActiveMode, tMode, sMode);
                return buildSample(0, effMode, packed, true);
            }

            long dTop = delta24(curTop, lastTopFrames);
            long dSub = delta24(curSub, lastSubFrames);
            lastTopFrames = curTop;
            lastSubFrames = curSub;
            lastSampleMs = nowMs;

            long effFrames = Math.max(dTop, dSub);
            int fps;
            int effMode;
            boolean idle;
            if (effFrames == 0L) {
                smoothedFps = 0.0;
                fps = 0;
                idle = true;
                effMode = resolveIdleMode(lastActiveMode, tMode, sMode);
            } else {
                double raw = (effFrames * 1000.0) / (double) dtMs;
                if (smoothedFps <= 0.0) {
                    smoothedFps = raw;
                } else {
                    smoothedFps = 0.5 * raw + 0.5 * smoothedFps;
                }
                fps = Math.max(1, (int) Math.round(smoothedFps));
                idle = false;
                effMode = resolveActiveMode(dTop, dSub, tMode, sMode);
                if (effMode != MODE_NONE) lastActiveMode = effMode;
            }
            return buildSample(fps, effMode, packed, idle);
        }

        private static Sample buildSample(int fps, int effMode, long packed, boolean idle) {
            boolean gpuAvail = hasFlag(packed, FLAG_GPU_AVAILABLE);
            boolean ubwc = hasFlag(packed, FLAG_UBWC);
            boolean syncCap = hasFlag(packed, FLAG_SYNC_FD_CAP);
            boolean syncExportOk = hasFlag(packed, FLAG_SYNC_EXPORT_OK);
            boolean syncPollFb = hasFlag(packed, FLAG_SYNC_POLL_FB);
            boolean hasSc = hasFlag(packed, FLAG_HAS_SC);
            boolean subActive = hasFlag(packed, FLAG_SUB_ACTIVE);
            int drvMode = driverMode(packed);
            int tone = classifyTone(effMode, gpuAvail, syncCap, syncPollFb);
            return new Sample(fps, effMode, gpuAvail, ubwc, syncCap, syncExportOk,
                syncPollFb, hasSc, subActive, idle, tone, drvMode);
        }
    }
}
