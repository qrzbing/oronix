package today.honkai.oronix.display;

import today.honkai.oronix.display.SurfaceSinkArbiterLogic.AcquireResult;
import today.honkai.oronix.display.SurfaceSinkArbiterLogic.DecisionKind;
import today.honkai.oronix.display.SurfaceSinkArbiterLogic.ReleaseResult;

public final class SurfaceSinkArbiterLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testBasicAcquireConfirmAndRelease() {
        SurfaceSinkArbiterLogic arb = new SurfaceSinkArbiterLogic();
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_NONE, "initial owner NONE");
        check(arb.currentLeaseId() == 0L, "initial lease 0");

        /* Invalid owners rejected */
        AcquireResult badNone = arb.acquire(SurfaceSinkArbiterLogic.OWNER_NONE, false);
        check(badNone.kind == DecisionKind.REJECT_BUSY && !badNone.isGranted(), "OWNER_NONE rejected");
        AcquireResult badHigh = arb.acquire(99, true);
        check(badHigh.kind == DecisionKind.REJECT_BUSY && !badHigh.isGranted(), "unknown owner rejected");

        /* Grant from NONE */
        AcquireResult a1 = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        check(a1.kind == DecisionKind.GRANTED && a1.isGranted() && a1.leaseId > 0L, "aquicast granted");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_AQUICAST, "owner is AQUICAST");

        /* Re-confirming active lease keeps same leaseId without suspending self */
        AcquireResult confirm = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, a1.leaseId, false);
        check(confirm.kind == DecisionKind.GRANTED && confirm.leaseId == a1.leaseId
            && confirm.suspendedOwner == SurfaceSinkArbiterLogic.OWNER_NONE,
            "confirming active lease returns GRANTED with same leaseId");

        /* Fresh acquire by same owner without matching existingLeaseId replaces stale lease */
        AcquireResult replace = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, 0L, false);
        check(replace.kind == DecisionKind.SUSPEND_AND_GRANT && replace.leaseId > a1.leaseId
            && replace.suspendedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST
            && replace.suspendedLeaseId == a1.leaseId && !replace.suspendedStacked,
            "same-owner replacement suspends old without stacking");
        check(arb.suspendedDepth() == 0, "same-owner replacement does not push stack");

        /* Stale release is no-op */
        ReleaseResult staleRel = arb.release(a1.leaseId);
        check(!staleRel.released && arb.currentLeaseId() == replace.leaseId, "stale release ignored");

        /* Active release returns to OWNER_NONE */
        ReleaseResult rel = arb.release(replace.leaseId);
        check(rel.released && rel.releasedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST
            && rel.resumedOwner == SurfaceSinkArbiterLogic.OWNER_NONE && rel.resumedLeaseId == 0L,
            "release returns to OWNER_NONE");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_NONE && arb.currentLeaseId() == 0L,
            "state cleared after release");
    }

    private static void testLocalDesktopPreemptedByAquicastAndAutoResumed() {
        SurfaceSinkArbiterLogic arb = new SurfaceSinkArbiterLogic();
        AcquireResult desk = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, false);
        check(desk.kind == DecisionKind.GRANTED, "LOCAL_DESKTOP granted");

        AcquireResult cast = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        check(cast.kind == DecisionKind.SUSPEND_AND_GRANT && cast.suspendedStacked
            && cast.suspendedOwner == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP
            && cast.suspendedLeaseId == desk.leaseId,
            "AQUICAST suspends LOCAL_DESKTOP and stacks it");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_AQUICAST, "active owner is AQUICAST");
        check(arb.suspendedDepth() == 1 && arb.isOwnerSuspended(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP),
            "LOCAL_DESKTOP on suspended stack");

        ReleaseResult castDone = arb.release(cast.leaseId);
        check(castDone.released && castDone.resumedOwner == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP
            && castDone.resumedLeaseId == desk.leaseId,
            "releasing AQUICAST auto-resumes LOCAL_DESKTOP with original leaseId");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP
            && arb.currentLeaseId() == desk.leaseId && arb.suspendedDepth() == 0,
            "LOCAL_DESKTOP restored active");
    }

    private static void testAquicastPromptAndForcePreemptByDesktop() {
        SurfaceSinkArbiterLogic arb = new SurfaceSinkArbiterLogic();
        AcquireResult cast = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        check(cast.isGranted(), "AQUICAST active");

        /* Without forcePreempt -> PREEMPT_WITH_PROMPT */
        AcquireResult promptLocal = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, false);
        check(promptLocal.kind == DecisionKind.PREEMPT_WITH_PROMPT && !promptLocal.isGranted()
            && promptLocal.blockingOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST,
            "LOCAL_DESKTOP without force prompts");
        AcquireResult promptExt = arb.acquire(SurfaceSinkArbiterLogic.OWNER_EXTERNAL_MULTIWIN, false);
        check(promptExt.kind == DecisionKind.PREEMPT_WITH_PROMPT && !promptExt.isGranted()
            && promptExt.blockingOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST,
            "EXTERNAL_MULTIWIN without force prompts");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_AQUICAST, "AQUICAST still active");

        /* Explicit user click (forcePreempt=true) suspends AQUICAST */
        AcquireResult desk = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, true);
        check(desk.kind == DecisionKind.SUSPEND_AND_GRANT && desk.suspendedStacked
            && desk.suspendedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST
            && desk.suspendedLeaseId == cast.leaseId,
            "forced LOCAL_DESKTOP suspends AQUICAST");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, "LOCAL_DESKTOP active");

        /* Releasing LOCAL_DESKTOP auto-resumes AQUICAST */
        ReleaseResult rel = arb.release(desk.leaseId);
        check(rel.released && rel.resumedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST
            && rel.resumedLeaseId == cast.leaseId,
            "releasing LOCAL_DESKTOP auto-resumes AQUICAST");
    }

    private static void testExternalMultiwinProtectionAndTwoLevelStack() {
        SurfaceSinkArbiterLogic arb = new SurfaceSinkArbiterLogic();
        AcquireResult local = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, false);
        AcquireResult cast = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        AcquireResult ext = arb.acquire(SurfaceSinkArbiterLogic.OWNER_EXTERNAL_MULTIWIN, true);

        check(ext.kind == DecisionKind.SUSPEND_AND_GRANT && arb.suspendedDepth() == 2,
            "2-level stack: [LOCAL_DESKTOP, AQUICAST], active=EXTERNAL_MULTIWIN");

        /* LOCAL_DESKTOP cannot hijack active EXTERNAL_MULTIWIN even with forcePreempt=true */
        AcquireResult hijack = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, true);
        check(hijack.kind == DecisionKind.REJECT_BUSY && !hijack.isGranted()
            && hijack.blockingOwner == SurfaceSinkArbiterLogic.OWNER_EXTERNAL_MULTIWIN,
            "EXTERNAL_MULTIWIN rejects LOCAL_DESKTOP preemption");

        /* AQUICAST without force prompts against EXTERNAL_MULTIWIN */
        AcquireResult castPrompt = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        check(castPrompt.kind == DecisionKind.PREEMPT_WITH_PROMPT
            && castPrompt.blockingOwner == SurfaceSinkArbiterLogic.OWNER_EXTERNAL_MULTIWIN,
            "AQUICAST prompts against EXTERNAL_MULTIWIN");

        /* Unwind 2-level stack in LIFO order */
        ReleaseResult r1 = arb.release(ext.leaseId);
        check(r1.resumedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST && r1.resumedLeaseId == cast.leaseId
            && arb.suspendedDepth() == 1, "unwinding EXTERNAL resumes AQUICAST");
        ReleaseResult r2 = arb.release(cast.leaseId);
        check(r2.resumedOwner == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP && r2.resumedLeaseId == local.leaseId
            && arb.suspendedDepth() == 0, "unwinding AQUICAST resumes LOCAL_DESKTOP");
        ReleaseResult r3 = arb.release(local.leaseId);
        check(r3.resumedOwner == SurfaceSinkArbiterLogic.OWNER_NONE && arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_NONE,
            "final release returns to OWNER_NONE");
    }

    private static void testCancelSuspendedLeaseAndSingleWindowPresentationCoexistence() {
        SurfaceSinkArbiterLogic arb = new SurfaceSinkArbiterLogic();
        AcquireResult cast = arb.acquire(SurfaceSinkArbiterLogic.OWNER_AQUICAST, false);
        AcquireResult desk = arb.acquire(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, true);
        check(arb.isOwnerSuspended(SurfaceSinkArbiterLogic.OWNER_AQUICAST), "AQUICAST suspended");

        /* CastServer stops while suspended -> removes from stack without disturbing active LOCAL_DESKTOP */
        ReleaseResult cancelCast = arb.release(cast.leaseId);
        check(cancelCast.released && cancelCast.releasedOwner == SurfaceSinkArbiterLogic.OWNER_AQUICAST
            && cancelCast.resumedOwner == SurfaceSinkArbiterLogic.OWNER_NONE,
            "releasing suspended lease removes it quietly");
        check(arb.currentOwner() == SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP
            && arb.suspendedDepth() == 0, "active LOCAL_DESKTOP undisturbed");

        /* Releasing LOCAL_DESKTOP now returns to OWNER_NONE instead of resuming dead AQUICAST */
        ReleaseResult doneDesk = arb.release(desk.leaseId);
        check(doneDesk.released && doneDesk.resumedOwner == SurfaceSinkArbiterLogic.OWNER_NONE,
            "no zombie resume after suspended owner released");

        /* D2 #6: Single-window WaylandPresentation remains OWNER_NONE and coexists with Aquicast */
        check(SurfaceSinkArbiterLogic.canSingleWindowPresentationCoexist(SurfaceSinkArbiterLogic.OWNER_NONE),
            "single-window presentation coexists with NONE");
        check(SurfaceSinkArbiterLogic.canSingleWindowPresentationCoexist(SurfaceSinkArbiterLogic.OWNER_AQUICAST),
            "single-window presentation coexists with AQUICAST");
        check("AQUICAST".equals(SurfaceSinkArbiterLogic.ownerName(SurfaceSinkArbiterLogic.OWNER_AQUICAST)),
            "ownerName AQUICAST");
        check("LOCAL_DESKTOP".equals(SurfaceSinkArbiterLogic.ownerName(SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP)),
            "ownerName LOCAL_DESKTOP");
        check("EXTERNAL_MULTIWIN".equals(SurfaceSinkArbiterLogic.ownerName(SurfaceSinkArbiterLogic.OWNER_EXTERNAL_MULTIWIN)),
            "ownerName EXTERNAL_MULTIWIN");
        check("NONE".equals(SurfaceSinkArbiterLogic.ownerName(SurfaceSinkArbiterLogic.OWNER_NONE)),
            "ownerName NONE");
    }

    public static void main(String[] args) {
        testBasicAcquireConfirmAndRelease();
        testLocalDesktopPreemptedByAquicastAndAutoResumed();
        testAquicastPromptAndForcePreemptByDesktop();
        testExternalMultiwinProtectionAndTwoLevelStack();
        testCancelSuspendedLeaseAndSingleWindowPresentationCoexistence();
        System.out.println("SurfaceSinkArbiterLogicTest: " + passed + " checks passed");
    }
}
