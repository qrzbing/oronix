package today.honkai.oronix.display;

import java.util.HashMap;
import java.util.Map;

/**
 * Process-wide singleton coordinator wrapping {@link SurfaceSinkArbiterLogic}.
 *
 * <p>Lock ordering invariant (D2 §1.6): the internal {@link #lock} is a pure leaf lock; all
 * {@link OwnerCallbacks#onSuspended(int)} and {@link OwnerCallbacks#onResumed(long)} callbacks
 * are invoked strictly AFTER releasing {@link #lock}, preventing AB-BA deadlocks with
 * {@code CastServer.encoderLock} or native {@code g_stream_ctl_lock}.</p>
 */
public final class SurfaceSinkArbiter {
    public interface OwnerCallbacks {
        void onSuspended(int byOwner);
        void onResumed(long leaseId);
    }

    private static final SurfaceSinkArbiter INSTANCE = new SurfaceSinkArbiter();

    private final Object lock = new Object();
    private final SurfaceSinkArbiterLogic logic = new SurfaceSinkArbiterLogic();
    private final Map<Long, OwnerCallbacks> callbacksByLease = new HashMap<>();

    private SurfaceSinkArbiter() {}

    public static SurfaceSinkArbiter getInstance() {
        return INSTANCE;
    }

    public int currentOwner() {
        synchronized (lock) {
            return logic.currentOwner();
        }
    }

    public long currentLeaseId() {
        synchronized (lock) {
            return logic.currentLeaseId();
        }
    }

    public boolean isOwnedBy(int owner) {
        synchronized (lock) {
            return logic.currentOwner() == owner;
        }
    }

    public boolean isActiveLease(long leaseId) {
        if (leaseId <= 0L) return false;
        synchronized (lock) {
            return logic.currentLeaseId() == leaseId && logic.currentOwner() != SurfaceSinkArbiterLogic.OWNER_NONE;
        }
    }

    public SurfaceSinkArbiterLogic.AcquireResult acquire(
            int owner, long existingLeaseId, boolean forcePreempt, OwnerCallbacks callbacks) {
        SurfaceSinkArbiterLogic.AcquireResult res;
        OwnerCallbacks toSuspend = null;

        synchronized (lock) {
            res = logic.acquire(owner, existingLeaseId, forcePreempt);
            if (res.isGranted()) {
                if (res.kind == SurfaceSinkArbiterLogic.DecisionKind.SUSPEND_AND_GRANT
                        && res.suspendedLeaseId > 0L) {
                    if (res.suspendedStacked) {
                        toSuspend = callbacksByLease.get(res.suspendedLeaseId);
                    } else {
                        toSuspend = callbacksByLease.remove(res.suspendedLeaseId);
                    }
                }
                if (callbacks != null) {
                    callbacksByLease.put(res.leaseId, callbacks);
                } else {
                    callbacksByLease.remove(res.leaseId);
                }
            }
        }

        /* Strictly invoke suspend callback outside leaf lock. */
        if (toSuspend != null) {
            try {
                toSuspend.onSuspended(owner);
            } catch (Throwable ignored) {}
        }
        return res;
    }

    public SurfaceSinkArbiterLogic.ReleaseResult release(long leaseId) {
        if (leaseId <= 0L) {
            return new SurfaceSinkArbiterLogic.ReleaseResult(
                false, SurfaceSinkArbiterLogic.OWNER_NONE, SurfaceSinkArbiterLogic.OWNER_NONE, 0L);
        }
        SurfaceSinkArbiterLogic.ReleaseResult res;
        OwnerCallbacks toResume = null;

        synchronized (lock) {
            res = logic.release(leaseId);
            if (res.released) {
                callbacksByLease.remove(leaseId);
            }
            if (res.resumedLeaseId > 0L) {
                toResume = callbacksByLease.get(res.resumedLeaseId);
            }
        }

        /* Strictly invoke resume callback outside leaf lock. */
        if (toResume != null) {
            try {
                toResume.onResumed(res.resumedLeaseId);
            } catch (Throwable ignored) {}
        }
        return res;
    }
}
