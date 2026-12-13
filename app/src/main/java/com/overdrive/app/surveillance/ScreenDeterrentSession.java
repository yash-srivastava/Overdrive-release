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
    private volatile boolean shown = false;
    private volatile boolean cutByCap = false;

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
        cutByCap = ScreenDeterrentPolicy.capRestartBlocks(cutByCap, now, prev, tailMs);
    }

    /** A motion session asks to start, or to extend the one that is showing. */
    int request(long now, long tailMs) {
        boolean open = inFlight.get();
        Runnable seam = afterSnapshot;
        if (seam != null) seam.run();
        if (!open && (cutByCap || ScreenDeterrentPolicy.cooldownBlocks(now, lastEndMs, cooldownMs))) {
            return OFF;
        }
        long wanted = now + tailMs;
        long bounded = ScreenDeterrentPolicy.boundedDeadline(wanted, open ? startMs : now, capMs);
        if (bounded < wanted) cutByCap = true;
        raiseDeadline(bounded);
        if (!inFlight.compareAndSet(false, true)) return EXTENDED;
        startMs = now;
        cutByCap = false;
        return STARTED;
    }

    /** A manual preview now holds the claim. */
    void beginPreview() {
    }

    /** The first frame of a motion session is on the layer. */
    void drawn() {
        shown = true;
    }

    /** Teardown, before the claim is released. */
    void ended(long now, boolean natural) {
        if (shown) {
            shown = false;
            lastEndMs = now;
        }
    }

    /** Settings reset. */
    void clearCapBlock() {
    }

    private void raiseDeadline(long target) {
        while (true) {
            long current = deadlineMs.get();
            if (target <= current || deadlineMs.compareAndSet(current, target)) return;
        }
    }
}
