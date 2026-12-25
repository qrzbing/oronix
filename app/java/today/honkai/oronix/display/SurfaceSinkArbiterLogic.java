package today.honkai.oronix.display;

/**
 * Pure-JVM arbitration state machine for the process-singleton EGL/GLES2 {@code g_sink}
 * compositor shared across Local Desktop, External Multi-Window Desktop, and Aquicast.
 *
 * <p>Single-window {@code WaylandPresentation} renders directly via {@code ASurfaceControl}
 * without acquiring {@code g_sink} and therefore stays {@link #OWNER_NONE}, preserving full
 * concurrency with Aquicast (D2 #6).</p>
 *
 * <p>Zero {@code android.*} dependencies so it runs directly under host JVM tests.</p>
 */
public final class SurfaceSinkArbiterLogic {
    public static final int OWNER_NONE = 0;
    public static final int OWNER_LOCAL_DESKTOP = 1;
    public static final int OWNER_EXTERNAL_MULTIWIN = 2;
    public static final int OWNER_AQUICAST = 3;

    public static final int MAX_SUSPENDED_DEPTH = 2;

    public enum DecisionKind {
        GRANTED,
        SUSPEND_AND_GRANT,
        PREEMPT_WITH_PROMPT,
        REJECT_BUSY
    }

    public static final class AcquireResult {
        public final DecisionKind kind;
        public final int grantedOwner;
        public final long leaseId;
        public final int suspendedOwner;
        public final long suspendedLeaseId;
        public final boolean suspendedStacked;
        public final int blockingOwner;

        private AcquireResult(
                DecisionKind kind,
                int grantedOwner,
                long leaseId,
                int suspendedOwner,
                long suspendedLeaseId,
                boolean suspendedStacked,
                int blockingOwner) {
            this.kind = kind;
            this.grantedOwner = grantedOwner;
            this.leaseId = leaseId;
            this.suspendedOwner = suspendedOwner;
            this.suspendedLeaseId = suspendedLeaseId;
            this.suspendedStacked = suspendedStacked;
            this.blockingOwner = blockingOwner;
        }

        public boolean isGranted() {
            return kind == DecisionKind.GRANTED || kind == DecisionKind.SUSPEND_AND_GRANT;
        }

        static AcquireResult granted(int owner, long leaseId) {
            return new AcquireResult(
                DecisionKind.GRANTED, owner, leaseId, OWNER_NONE, 0L, false, OWNER_NONE);
        }

        static AcquireResult suspendAndGrant(
                int owner, long leaseId, int suspendedOwner, long suspendedLeaseId, boolean stacked) {
            return new AcquireResult(
                DecisionKind.SUSPEND_AND_GRANT, owner, leaseId,
                suspendedOwner, suspendedLeaseId, stacked, OWNER_NONE);
        }

        static AcquireResult prompt(int blockingOwner) {
            return new AcquireResult(
                DecisionKind.PREEMPT_WITH_PROMPT, OWNER_NONE, 0L,
                OWNER_NONE, 0L, false, blockingOwner);
        }

        static AcquireResult reject(int blockingOwner) {
            return new AcquireResult(
                DecisionKind.REJECT_BUSY, OWNER_NONE, 0L,
                OWNER_NONE, 0L, false, blockingOwner);
        }
    }

    public static final class ReleaseResult {
        public final boolean released;
        public final int releasedOwner;
        public final int resumedOwner;
        public final long resumedLeaseId;

        public ReleaseResult(boolean released, int releasedOwner, int resumedOwner, long resumedLeaseId) {
            this.released = released;
            this.releasedOwner = releasedOwner;
            this.resumedOwner = resumedOwner;
            this.resumedLeaseId = resumedLeaseId;
        }
    }

    private int currentOwner = OWNER_NONE;
    private long currentLeaseId = 0L;
    private long nextLeaseSeq = 0L;

    private final int[] suspendedOwners = new int[MAX_SUSPENDED_DEPTH];
    private final long[] suspendedLeases = new long[MAX_SUSPENDED_DEPTH];
    private int suspendedDepth = 0;

    public static boolean isValidActiveOwner(int owner) {
        return owner == OWNER_LOCAL_DESKTOP
            || owner == OWNER_EXTERNAL_MULTIWIN
            || owner == OWNER_AQUICAST;
    }

    public static String ownerName(int owner) {
        switch (owner) {
            case OWNER_NONE: return "NONE";
            case OWNER_LOCAL_DESKTOP: return "LOCAL_DESKTOP";
            case OWNER_EXTERNAL_MULTIWIN: return "EXTERNAL_MULTIWIN";
            case OWNER_AQUICAST: return "AQUICAST";
            default: return "UNKNOWN(" + owner + ")";
        }
    }

    /**
     * Single-window {@code WaylandPresentation} uses direct {@code ASurfaceControl} attachment
     * rather than {@code g_sink}; it stays {@link #OWNER_NONE} and always coexists with Aquicast.
     */
    public static boolean canSingleWindowPresentationCoexist(int activeSinkOwner) {
        return activeSinkOwner == OWNER_NONE || isValidActiveOwner(activeSinkOwner);
    }

    public int currentOwner() {
        return currentOwner;
    }

    public long currentLeaseId() {
        return currentLeaseId;
    }

    public int suspendedDepth() {
        return suspendedDepth;
    }

    public boolean isOwnerSuspended(int owner) {
        for (int i = 0; i < suspendedDepth; i++) {
            if (suspendedOwners[i] == owner) return true;
        }
        return false;
    }

    public long suspendedLeaseForOwner(int owner) {
        for (int i = 0; i < suspendedDepth; i++) {
            if (suspendedOwners[i] == owner) return suspendedLeases[i];
        }
        return 0L;
    }

    public void reset() {
        currentOwner = OWNER_NONE;
        currentLeaseId = 0L;
        suspendedDepth = 0;
        for (int i = 0; i < MAX_SUSPENDED_DEPTH; i++) {
            suspendedOwners[i] = OWNER_NONE;
            suspendedLeases[i] = 0L;
        }
    }

    public AcquireResult acquire(int owner, boolean forcePreempt) {
        return acquire(owner, 0L, forcePreempt);
    }

    /**
     * Requests or confirms ownership of {@code g_sink}.
     *
     * @param owner           one of {@link #OWNER_LOCAL_DESKTOP}, {@link #OWNER_EXTERNAL_MULTIWIN},
     *                        or {@link #OWNER_AQUICAST}
     * @param existingLeaseId caller's existing lease ID if re-confirming (e.g. Aquicast encoder
     *                        reopen), or {@code 0} for a fresh request
     * @param forcePreempt    {@code true} when explicitly initiated by user action (allows
     *                        preempting active Aquicast)
     */
    public AcquireResult acquire(int owner, long existingLeaseId, boolean forcePreempt) {
        if (!isValidActiveOwner(owner)) {
            return AcquireResult.reject(currentOwner);
        }

        if (currentOwner == OWNER_NONE) {
            removeSuspendedByOwner(owner);
            long lease = ++nextLeaseSeq;
            currentOwner = owner;
            currentLeaseId = lease;
            return AcquireResult.granted(owner, lease);
        }

        if (currentOwner == owner) {
            if (existingLeaseId > 0L && existingLeaseId == currentLeaseId) {
                return AcquireResult.granted(owner, currentLeaseId);
            }
            /* Fresh session of the same owner kind supersedes the stale active lease. */
            int prevOwner = currentOwner;
            long prevLease = currentLeaseId;
            removeSuspendedByOwner(owner);
            long lease = ++nextLeaseSeq;
            currentOwner = owner;
            currentLeaseId = lease;
            return AcquireResult.suspendAndGrant(owner, lease, prevOwner, prevLease, false);
        }

        if (currentOwner == OWNER_LOCAL_DESKTOP) {
            /* Both AQUICAST and EXTERNAL_MULTIWIN suspend LOCAL_DESKTOP and auto-resume it on release. */
            return preemptCurrentAndStack(owner);
        }

        if (currentOwner == OWNER_AQUICAST) {
            if (!forcePreempt) {
                return AcquireResult.prompt(OWNER_AQUICAST);
            }
            return preemptCurrentAndStack(owner);
        }

        if (currentOwner == OWNER_EXTERNAL_MULTIWIN) {
            if (owner == OWNER_LOCAL_DESKTOP) {
                /* Active external multi-window desktop must never be hijacked by local screen. */
                return AcquireResult.reject(OWNER_EXTERNAL_MULTIWIN);
            }
            /* OWNER_AQUICAST requesting while EXTERNAL_MULTIWIN is active. */
            if (!forcePreempt) {
                return AcquireResult.prompt(OWNER_EXTERNAL_MULTIWIN);
            }
            return preemptCurrentAndStack(owner);
        }

        return AcquireResult.reject(currentOwner);
    }

    /**
     * Releases either the active lease (auto-resuming the top of the suspended stack if any)
     * or a suspended lease waiting on the stack.
     */
    public ReleaseResult release(long leaseId) {
        if (leaseId <= 0L) {
            return new ReleaseResult(false, OWNER_NONE, OWNER_NONE, 0L);
        }
        if (leaseId == currentLeaseId && currentOwner != OWNER_NONE) {
            int relOwner = currentOwner;
            if (suspendedDepth > 0) {
                int topIdx = --suspendedDepth;
                int nextOwner = suspendedOwners[topIdx];
                long nextLease = suspendedLeases[topIdx];
                suspendedOwners[topIdx] = OWNER_NONE;
                suspendedLeases[topIdx] = 0L;
                currentOwner = nextOwner;
                currentLeaseId = nextLease;
                return new ReleaseResult(true, relOwner, nextOwner, nextLease);
            }
            currentOwner = OWNER_NONE;
            currentLeaseId = 0L;
            return new ReleaseResult(true, relOwner, OWNER_NONE, 0L);
        }

        for (int i = 0; i < suspendedDepth; i++) {
            if (suspendedLeases[i] == leaseId) {
                int relOwner = suspendedOwners[i];
                removeSuspendedAt(i);
                return new ReleaseResult(true, relOwner, OWNER_NONE, 0L);
            }
        }

        return new ReleaseResult(false, OWNER_NONE, OWNER_NONE, 0L);
    }

    private AcquireResult preemptCurrentAndStack(int newOwner) {
        int prevOwner = currentOwner;
        long prevLease = currentLeaseId;
        removeSuspendedByOwner(newOwner);
        pushSuspended(prevOwner, prevLease);
        long lease = ++nextLeaseSeq;
        currentOwner = newOwner;
        currentLeaseId = lease;
        return AcquireResult.suspendAndGrant(newOwner, lease, prevOwner, prevLease, true);
    }

    private void pushSuspended(int owner, long leaseId) {
        removeSuspendedByOwner(owner);
        if (suspendedDepth >= MAX_SUSPENDED_DEPTH) {
            /* Drop oldest entry if stack somehow reached capacity. */
            removeSuspendedAt(0);
        }
        suspendedOwners[suspendedDepth] = owner;
        suspendedLeases[suspendedDepth] = leaseId;
        suspendedDepth++;
    }

    private void removeSuspendedByOwner(int owner) {
        for (int i = 0; i < suspendedDepth; i++) {
            if (suspendedOwners[i] == owner) {
                removeSuspendedAt(i);
                return;
            }
        }
    }

    private void removeSuspendedAt(int idx) {
        for (int j = idx + 1; j < suspendedDepth; j++) {
            suspendedOwners[j - 1] = suspendedOwners[j];
            suspendedLeases[j - 1] = suspendedLeases[j];
        }
        suspendedDepth--;
        suspendedOwners[suspendedDepth] = OWNER_NONE;
        suspendedLeases[suspendedDepth] = 0L;
    }
}
