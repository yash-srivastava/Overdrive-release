package com.overdrive.app.surveillance;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Restart and cap bookkeeping for the motion-triggered screen warning, kept free of Android calls
 * and driven by an explicit clock so the session transitions can be unit tested. It shares the
 * session claim and the deadline with {@link ScreenDeterrent}, which owns rendering and teardown.
 */
final class ScreenDeterrentSession {

    static final int OFF = 0;
    static final int EXTENDED = 1;
    static final int STARTED = 2;

    private final AtomicBoolean inFlight;
    private final AtomicLong deadlineMs;

    private volatile long capMs = 0;
    private volatile long cooldownMs = 0;
    private volatile long startMs = 0;
    private volatile long lastEndMs = 0;
    private volatile long lastMotionMs = 0;
    /** True while a motion session (not a manual preview) holds the claim. */
    private volatile boolean motionOwned = false;
    private volatile boolean shown = false;
    /** The last shown motion session ended by reaching its cap; restarts wait for motion to clear. */
    private volatile boolean cutByCap = false;
    /** Bumped by {@link #clearCapBlock}; a session claimed before it cannot set the block. */
    private long resetEpoch = 0;
    private volatile long claimEpoch = 0;

    /** Test seam: runs between the session snapshot and the claim, where a teardown can land. */
    volatile Runnable afterSnapshot;

    ScreenDeterrentSession(AtomicBoolean inFlight, AtomicLong deadlineMs) {
        this.inFlight = inFlight;
        this.deadlineMs = deadlineMs;
    }

    void configure(long capMs, long cooldownMs) {
        this.capMs = capMs;
        this.cooldownMs = cooldownMs;
    }

    /** Every motion call, before its evidence is filtered. */
    void noteMotion(long now, long tailMs) {
        long prev = lastMotionMs;
        lastMotionMs = now;
        // Clear only: the render thread may set the block concurrently.
        if (cutByCap && !(capMs > 0
                && ScreenDeterrentPolicy.capRestartBlocks(true, now, prev, tailMs))) {
            cutByCap = false;
        }
    }

    /** A motion session asks to start, or to extend the one that is showing. */
    int request(long now, long tailMs) {
        boolean open = inFlight.get();
        Runnable seam = afterSnapshot;
        if (seam != null) seam.run();
        if (!open && restartBlocked(now)) return OFF;
        // A preview's extension is bounded from now: it has no motion session start.
        long start = open && motionOwned ? startMs : now;
        raiseDeadline(ScreenDeterrentPolicy.boundedDeadline(now + tailMs, start, capMs));
        if (!inFlight.compareAndSet(false, true)) return EXTENDED;
        // The snapshot may be stale: a teardown can have published its end after it was taken,
        // so check the gates again before owning the session.
        if (restartBlocked(now)) {
            deadlineMs.set(0);
            inFlight.set(false);
            return OFF;
        }
        startMs = now;
        motionOwned = true;
        shown = false;
        claimEpoch = resetEpoch;
        raiseDeadline(ScreenDeterrentPolicy.boundedDeadline(now + tailMs, now, capMs));
        return STARTED;
    }

    /** A manual preview now holds the claim. */
    void beginPreview() {
        motionOwned = false;
    }

    /** The first frame of a motion session is on the layer. */
    void drawn() {
        shown = true;
    }

    /**
     * Teardown, before the claim is released. Only a displayed motion session that ran into its
     * cap and ended on its own sets the restart block; any other end clears it.
     */
    synchronized void ended(long now, boolean natural) {
        boolean wasShown = shown;
        shown = false;
        if (!motionOwned) return;
        if (wasShown) lastEndMs = now;
        // The session's final deadline, not the teardown time: a tail that ended just before the
        // cap must not count as cut by it.
        cutByCap = natural && wasShown && capMs > 0 && deadlineMs.get() >= startMs + capMs
                && claimEpoch == resetEpoch;
    }

    /** Settings reset: no session started earlier may leave a restart block behind. */
    synchronized void clearCapBlock() {
        resetEpoch++;
        cutByCap = false;
    }

    private boolean restartBlocked(long now) {
        return (capMs > 0 && cutByCap)
                || ScreenDeterrentPolicy.cooldownBlocks(now, lastEndMs, cooldownMs);
    }

    private void raiseDeadline(long target) {
        while (true) {
            long current = deadlineMs.get();
            if (target <= current || deadlineMs.compareAndSet(current, target)) return;
        }
    }

    /** True while a session (motion or manual preview) holds the claim and its deadline is still in the future. */
    boolean isSessionLive(long now) {
        return inFlight.get() && deadlineMs.get() > now;
    }
}
