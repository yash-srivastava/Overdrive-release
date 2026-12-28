package com.overdrive.app.overlay;

/**
 * Whether the setup guide shows after an install or update.
 *
 * <p>The guide steps aside for the opt-in automatic re-apply only while that can actually act: its
 * accessibility service is connected and attempts are left. A service that is merely listed in the
 * settings is no promise: BYD's start gate can refuse its bind after an install, and then nothing
 * ever runs. The install is marked seen only once nothing is left for the guide to do. While the
 * car isn't parked the re-apply waits, and so does the guide: no setup dialog on the road.
 */
final class SetupGuidePolicy {

    /** How long a fresh process may take to connect the service before the guide shows instead. */
    static final long SERVICE_WAIT_MS = 60_000L;

    /** The automatic re-apply as the guide sees it. */
    enum Reapply {
        /** Not opted in, or no BYD dialog to drive on this car (DiLink 5: no earlier install had the step). */
        OFF,
        /** Re-applied for this install. */
        DONE,
        /** Out of attempts for this install (DiLink 5: the launch's apply failed). */
        GAVE_UP,
        /** Its service is connected and it will run (DiLink 5: the launch's apply is running). */
        ACTING,
        /** Its service isn't connected (yet) (DiLink 5: the launch's apply hasn't started yet). */
        CONNECTING
    }

    enum Decision {
        SHOW,
        /** Nothing left for the guide on this install. */
        MARK_SEEN,
        /** The re-apply is on it; decide again when it finishes or stalls. */
        LEAVE_TO_REAPPLY,
        /** Give the service {@link #SERVICE_WAIT_MS} to connect, then decide again. */
        WAIT_FOR_SERVICE
    }

    private SetupGuidePolicy() {
    }

    static Reapply reapplyState(boolean optedIn, boolean done, boolean attemptsLeft,
                                boolean connected) {
        if (!optedIn) return Reapply.OFF;
        if (done) return Reapply.DONE;
        if (!attemptsLeft) return Reapply.GAVE_UP;
        return connected ? Reapply.ACTING : Reapply.CONNECTING;
    }

    /**
     * @param waitedForServiceMs how long this process has been waiting for the service, counted
     *                           from the guide's first look while it was unconnected
     */
    static Decision decide(boolean isUpdate, boolean stepNeeded, boolean overlayGranted,
                           Reapply reapply, long waitedForServiceMs) {
        if (!isUpdate || !overlayGranted) return Decision.SHOW;
        if (!stepNeeded) return Decision.MARK_SEEN;
        switch (reapply) {
            case DONE:
                return Decision.MARK_SEEN;
            case ACTING:
                return Decision.LEAVE_TO_REAPPLY;
            case CONNECTING:
                return waitedForServiceMs < SERVICE_WAIT_MS
                        ? Decision.WAIT_FOR_SERVICE : Decision.SHOW;
            default:
                return Decision.SHOW;
        }
    }
}
