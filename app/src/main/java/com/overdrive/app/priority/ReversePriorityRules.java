package com.overdrive.app.priority;

/**
 * The pure part of {@link ReversePriority}: from ACC, the gear, BYD's camera view and the clock, why OverDrive's
 * non-critical work waits now, and when that can change without a new input. Every input is passed in (uptime ms),
 * so it runs in a plain JVM test.
 *
 * <p>The reasons:
 * <ul>
 *   <li>{@link #R}: the car is in R;</li>
 *   <li>{@link #VIEW}: BYD's camera view is up: its app in front on display 0 (the foreground tracker), or the
 *   camera view watch's look within {@link #LOOK_FRESH_MS} (it looks every second for a minute after each R, and
 *   reads BYD's property where the task list can't be read). Without R it counts {@link #VIEW_ALONE_MAX_MS} at most
 *   after the car left R or the view came up, so a view BYD leaves up (it can stay until the steering-wheel camera
 *   key) can't hold OverDrive back for the rest of the drive;</li>
 *   <li>{@link #HOLD}: {@link #HOLD_MS} after the last of those two ended, so R to D to R in a parking shuffle, or
 *   the view closing and opening again, is one stretch;</li>
 *   <li>{@link #STARTUP}: the first {@link #STARTUP_MS} after ACC-on, when the head unit is busiest;</li>
 *   <li>{@link #BOOT}: the daemon's own start until it hears ACC ({@link #BOOT_MAX_MS} at most): the head unit waking
 *   with the car starts it, and its start-up work belongs to the ACC-on start-up then.</li>
 * </ul>
 * Nothing holds with ACC off; ACC off forgets the gear and the view.
 */
final class ReversePriorityRules {
    /** After R and BYD's camera view have both ended. */
    static final long HOLD_MS = 2_000L;
    /** After ACC-on, non-critical work starts no sooner than this. */
    static final long STARTUP_MS = 45_000L;
    /** BYD's camera view without R holds this long at most. */
    static final long VIEW_ALONE_MAX_MS = 120_000L;
    /** The watch's look that saw the view up counts this long (it looks every second while it looks). */
    static final long LOOK_FRESH_MS = 2_500L;
    /** From the daemon's start, how long it waits at most to hear ACC. */
    static final long BOOT_MAX_MS = 15_000L;

    static final int R = 1;
    static final int VIEW = 1 << 1;
    static final int HOLD = 1 << 2;
    static final int STARTUP = 1 << 3;
    static final int BOOT = 1 << 4;
    /** The reasons that are BYD's camera view (reverse priority proper). */
    static final int REVERSE = R | VIEW | HOLD;

    /** ACC heard at least once. */
    private boolean accKnown;
    /** When the daemon started, while ACC is not known yet (-1: not booting). */
    private long bootAt = -1L;
    private boolean accOn;
    private long accOnAt = -1L;
    private boolean inR;
    /** When the car last left R (-1: not since ACC-on). */
    private long rEndedAt = -1L;
    /** Since when BYD's camera app is in front (the foreground tracker), -1 while it isn't. */
    private long frontSince = -1L;
    /** Since when the watch's looks see the view up, and its latest such look; -1 when the last look saw it down. */
    private long lookSince = -1L;
    private long lookAt = -1L;
    /** When R or the view last stopped holding on an input (-1: never); the hold runs from there. */
    private long endedAt = -1L;

    /** The daemon started at {@code now}: until ACC is heard it is a start-up ({@link #BOOT}). */
    void boot(long now) {
        if (!accKnown) bootAt = now;
    }

    /** ACC as heard at {@code now}. An OFF to ON starts the start-up window; OFF forgets everything else. */
    void acc(boolean on, long now) {
        boolean known = accKnown;
        accKnown = true;
        bootAt = -1L;
        if (known && on == accOn) return;
        accOn = on;
        inR = false;
        rEndedAt = -1L;
        frontSince = -1L;
        lookSince = -1L;
        lookAt = -1L;
        endedAt = -1L;
        accOnAt = on ? now : -1L;
    }

    /** The gear as heard at {@code now}: in R or not. */
    void gear(boolean r, long now) {
        if (r == inR) return;
        boolean was = core(now);
        inR = r;
        if (!r) rEndedAt = now;
        ended(was, now);
    }

    /** Whether BYD's camera app is in front on display 0, as the foreground tracker heard it at {@code now}. */
    void front(boolean up, long now) {
        if (up == (frontSince >= 0L)) return;
        boolean was = core(now);
        frontSince = up ? now : -1L;
        ended(was, now);
    }

    /** The camera view watch's look at {@code now}: up or not (an unknown look is not passed in). */
    void look(boolean up, long now) {
        boolean was = core(now);
        if (up) {
            if (!lookFresh(now)) lookSince = now;
            lookAt = now;
        } else {
            lookSince = -1L;
            lookAt = -1L;
        }
        ended(was, now);
    }

    /** R or the view held before an input and doesn't after it: the hold starts now. */
    private void ended(boolean was, long now) {
        if (was && !core(now)) endedAt = now;
    }

    private boolean lookFresh(long now) {
        return lookAt >= 0L && now - lookAt < LOOK_FRESH_MS;
    }

    /** Since when the view is up now (by either), or -1. */
    private long viewSince(long now) {
        long since = frontSince;
        if (lookFresh(now) && (since < 0L || lookSince < since)) since = lookSince;
        return since;
    }

    /** R, or the view within its bound. */
    private boolean core(long now) {
        return accOn && (inR || viewCounts(now));
    }

    private boolean viewCounts(long now) {
        long since = viewSince(now);
        if (since < 0L) return false;
        if (inR) return true;
        return now - Math.max(since, rEndedAt) < VIEW_ALONE_MAX_MS;
    }

    /** The reasons in force at {@code now} (0: nothing holds). */
    int reasons(long now) {
        if (!accKnown) return bootAt >= 0L && now - bootAt < BOOT_MAX_MS ? BOOT : 0;
        if (!accOn) return 0;
        int r = 0;
        if (inR) r |= R;
        if (viewCounts(now)) r |= VIEW;
        if (r == 0 && endedAt >= 0L && now - endedAt < HOLD_MS) r |= HOLD;
        if (accOnAt >= 0L && now - accOnAt < STARTUP_MS) r |= STARTUP;
        return r;
    }

    /** When {@link #reasons} can next change with no new input (uptime ms), or -1. */
    long nextChangeAt(long now) {
        if (!accKnown) return bootAt >= 0L && now - bootAt < BOOT_MAX_MS ? bootAt + BOOT_MAX_MS : -1L;
        if (!accOn) return -1L;
        long next = Long.MAX_VALUE;
        if (accOnAt >= 0L && now - accOnAt < STARTUP_MS) next = Math.min(next, accOnAt + STARTUP_MS);
        if (viewCounts(now)) {
            if (!inR) next = Math.min(next, Math.max(viewSince(now), rEndedAt) + VIEW_ALONE_MAX_MS);
            // The view by the watch's look alone ends when the look goes stale.
            if (frontSince < 0L && lookFresh(now)) next = Math.min(next, lookAt + LOOK_FRESH_MS);
        }
        if (!core(now) && endedAt >= 0L && now - endedAt < HOLD_MS) next = Math.min(next, endedAt + HOLD_MS);
        return next == Long.MAX_VALUE ? -1L : next;
    }

    /** When ACC came on (uptime ms), or -1 while it is off. */
    long accOnAt() {
        return accOnAt;
    }

    /** Reasons in a few words, for the log: "R, BYD's camera view up". */
    static String describe(int reasons) {
        StringBuilder b = new StringBuilder();
        if ((reasons & R) != 0) b.append("R");
        if ((reasons & VIEW) != 0) b.append(b.length() > 0 ? ", " : "").append("BYD's camera view up");
        if ((reasons & HOLD) != 0) b.append(b.length() > 0 ? ", " : "").append("just after BYD's camera view");
        if ((reasons & STARTUP) != 0) b.append(b.length() > 0 ? ", " : "").append("ACC-on start-up");
        if ((reasons & BOOT) != 0) b.append(b.length() > 0 ? ", " : "").append("daemon start, ACC not heard yet");
        return b.length() > 0 ? b.toString() : "nothing";
    }
}
