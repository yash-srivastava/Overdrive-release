package com.overdrive.app.camera;

/**
 * BYD100F only (#1001): hold our stall restart after the car's own camera view takes the stream.
 *
 * <p>On BYD100F the AVMCamera event callback reports {@link #EVENT_CAR_VIEW_TOOK_STREAM} at the
 * moment our frames stop, ahead of a shift into R and also in D (the car's camera button). The
 * car's camera-user binder is missing on this firmware, so the coordinator cannot see the car's
 * view; without this hold the frame-stall watchdog reopens our camera about 4 s later and takes the
 * stream back while the car's view is still on screen, which freezes that view.
 *
 * <p>The hold ends as soon as our frames come back on their own, and is bounded: up to
 * {@link #CAR_VIEW_R_MAX_MS} from the event while the car is in R, otherwise
 * {@link #CAR_VIEW_MAX_MS}. After that the stall restart runs as before.
 */
public final class CarViewStreamHold {

    /** AVMCamera event seen when the car's own camera view takes the stream from us. */
    public static final int EVENT_CAR_VIEW_TOOK_STREAM = 1008;
    /** Longest hold after the event while the car is not in R. */
    public static final long CAR_VIEW_MAX_MS = 30_000L;
    /** Longest hold after the event while the car is in R. */
    public static final long CAR_VIEW_R_MAX_MS = 120_000L;
    /** A frame this soon after the event may have been in flight already; it does not end the hold. */
    public static final long FRAME_RESUME_GRACE_MS = 500L;
    /**
     * Absolute cap after the event while the car's factory camera view is still on top (#1001
     * follow-up): past the R / non-R cap the hold continues only while that view is open, and never
     * longer than this, so a probe that keeps answering "on top" can't hold forever.
     */
    public static final long FACTORY_VIEW_CAP_MS = 5L * 60_000L;
    /** Longest a cold camera open waits for the factory view to close. */
    public static final long FACTORY_VIEW_OPEN_DEFER_MS = 30_000L;

    /** {@link #holdDecision} results. */
    static final int NO_HOLD = 0;
    static final int HOLD = 1;
    static final int HOLD_FACTORY_VIEW = 2;
    static final int LAPSED = 3;
    static final int CAPPED = 4;

    private CarViewStreamHold() {
    }

    /**
     * @param applies          BYD100F unit on an AVMCamera path
     * @param eventMs          elapsedRealtime of the last event, or 0 when none is pending
     * @param framesResumed    a real frame arrived after the event (past the grace)
     * @param freshGear        live gear, or a non-gear value when unknown or stale
     * @param nowMs            elapsedRealtime
     */
    static boolean shouldHold(boolean applies, long eventMs, boolean framesResumed,
                              int freshGear, long nowMs) {
        if (!applies || eventMs <= 0L || framesResumed) return false;
        long age = Math.max(0L, nowMs - eventMs);
        long cap = freshGear == com.overdrive.app.monitor.GearMonitor.GEAR_R
                ? CAR_VIEW_R_MAX_MS : CAR_VIEW_MAX_MS;
        return age < cap;
    }

    /**
     * The car-view hold with the factory-view extension.
     *
     * @param factoryTop read only once the timed hold is over: whether the factory camera view
     *                   is on top (null when unknown, which never extends the hold)
     * @return {@link #NO_HOLD} (no event, or frames came back), {@link #HOLD} (timed hold),
     *         {@link #HOLD_FACTORY_VIEW} (past the timer, the factory view is still open),
     *         {@link #LAPSED} (timer over, view gone or unknown) or {@link #CAPPED} (the view is
     *         still open but {@link #FACTORY_VIEW_CAP_MS} has passed)
     */
    static int holdDecision(boolean applies, long eventMs, boolean framesResumed, int freshGear,
                            long nowMs, java.util.function.Supplier<Boolean> factoryTop) {
        if (!applies || eventMs <= 0L || framesResumed) return NO_HOLD;
        if (shouldHold(true, eventMs, false, freshGear, nowMs)) return HOLD;
        Boolean top = factoryTop == null ? null : factoryTop.get();
        if (!Boolean.TRUE.equals(top)) return LAPSED;
        return Math.max(0L, nowMs - eventMs) < FACTORY_VIEW_CAP_MS ? HOLD_FACTORY_VIEW : CAPPED;
    }

    /** True while {@link #holdDecision} keeps our restart off. */
    static boolean holds(int decision) {
        return decision == HOLD || decision == HOLD_FACTORY_VIEW;
    }

    /**
     * Cold camera open on BYD100F: true to wait because the car's factory camera view is on top,
     * up to {@link #FACTORY_VIEW_OPEN_DEFER_MS}. Unknown never waits.
     */
    static boolean deferOpenForFactoryView(boolean applies, Boolean factoryTop, long waitedMs) {
        return applies && Boolean.TRUE.equals(factoryTop) && waitedMs < FACTORY_VIEW_OPEN_DEFER_MS;
    }

    /**
     * BYD100F HAL-error reopen: true to drop it because the car's own view has the stream (the
     * same hold as the stall restart; the stall watchdog recovers when it ends).
     *
     * @param word a {@link CarViewStreamState} word
     */
    static boolean errorRestartHeld(boolean applies, long word, int freshGear, long nowMs) {
        return errorRestartHeld(applies, word, freshGear, nowMs, null);
    }

    /** As above, also held while the factory camera view is on top (bounded by the cap). */
    static boolean errorRestartHeld(boolean applies, long word, int freshGear, long nowMs,
                                    java.util.function.Supplier<Boolean> factoryTop) {
        return word != 0L && holds(holdDecision(applies, CarViewStreamState.eventMs(word),
                CarViewStreamState.resumed(word), freshGear, nowMs, factoryTop));
    }

    /** True when a frame at {@code frameMs} shows our stream came back after the event. */
    static boolean frameEndsHold(long eventMs, long frameMs) {
        return eventMs > 0L && frameMs - eventMs >= FRAME_RESUME_GRACE_MS;
    }
}
