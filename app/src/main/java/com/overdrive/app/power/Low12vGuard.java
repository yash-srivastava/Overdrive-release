package com.overdrive.app.power;

import java.util.Locale;

/**
 * Says when a parked car's 12 V battery is so nearly empty that OverDrive has to stop while the car can still start.
 *
 * <p>The numbers come from drivers' logs. A lead battery rests at 12.4 to 12.9 V and has little left at 11.5 V. A lithium
 * one (LFP) stays between 13.1 and 13.3 V until it is nearly empty, and 12.7 V, where a lead battery is still full, is
 * about its last fifth. So a lithium battery has to be recognised first: hours after its last charge, a lead battery
 * never comes up with a new reading of 13.1 V or more.
 *
 * <p>How long a reading stands still says nothing. The car's network sleeps while parked, and healthy cars show one value
 * for up to eight hours.
 *
 * <p>Pure Java, one thread. It expects a reading a minute; after a gap (the head unit slept) every clock starts over,
 * because the car may have charged meanwhile.
 */
final class Low12vGuard {
    static final double EMPTY = 11.5;
    static final double LITHIUM_EMPTY = 12.7;
    /** A battery at rest shows this much hours after a charge only if it is a lithium one. */
    static final double LITHIUM_REST = 13.1;
    /** At or above this the car is charging it, or has only just stopped. */
    static final double CHARGING = 13.45;
    /** Seen earlier in the park, so {@link #EMPTY} is a battery that ran down and not a reading that is always wrong. */
    static final double PLAUSIBLE = 12.0;

    /** A battery drops for a minute or two whenever the car wakes. */
    static final long HOLD_MS = 20 * 60_000L;
    static final long RESTED_MS = 2 * 3_600_000L;
    /** So a reading caught on its way down from the last charge doesn't count. */
    static final long CONFIRM_MS = 30 * 60_000L;
    /** A car that still tops its lithium battery up every few hours never gets here. */
    static final long LITHIUM_UNCHARGED_MS = 6 * 3_600_000L;
    static final long GAP_MS = 5 * 60_000L;

    private long lastAt = -1L;
    private double last;
    private long chargedAt;
    private long lowSince = -1L;
    /** When a new reading came up that only a lithium battery shows. */
    private long restedAt = -1L;
    /** Since the last charge: every reading was a lithium battery's, and the car said it wasn't charging. */
    private boolean restedHigh;
    private boolean plausible;
    private boolean lithium;
    private boolean tripped;

    /**
     * One reading.
     *
     * @param dcMode what the car says about charging its 12 V battery: 0 = not charging, null = not known
     * @return why OverDrive has to stop, once; else null
     */
    String observe(long nowMs, double volts, Integer dcMode) {
        if (!(volts >= 6.0 && volts <= 17.0)) return null;
        boolean fresh = lastAt < 0 || nowMs - lastAt > GAP_MS;
        double before = last;
        lastAt = nowMs;
        last = Math.round(volts * 10.0) / 10.0;
        if (fresh) charged(nowMs);
        if (volts >= PLAUSIBLE) plausible = true;
        if (volts >= CHARGING || (dcMode != null && dcMode != 0)) {
            charged(nowMs);
            return null;
        }
        if (last < LITHIUM_REST || dcMode == null) restedHigh = false;
        if (restedAt < 0 && last < before && nowMs - chargedAt >= RESTED_MS) restedAt = nowMs;
        if (restedHigh && restedAt >= 0 && nowMs - restedAt >= CONFIRM_MS) lithium = true;

        boolean low = (plausible && last <= EMPTY)
                || (lithium && last <= LITHIUM_EMPTY && nowMs - chargedAt >= LITHIUM_UNCHARGED_MS);
        if (!low) {
            lowSince = -1L;
        } else if (lowSince < 0) {
            lowSince = nowMs;
        } else if (!tripped && nowMs - lowSince >= HOLD_MS) {
            tripped = true;
            return String.format(Locale.US, "%.1f V%s for %d min, not charged for %.1f h", last,
                    lithium ? " (lithium)" : "", (nowMs - lowSince) / 60_000L, (nowMs - chargedAt) / 3_600_000.0);
        }
        return null;
    }

    private void charged(long nowMs) {
        chargedAt = nowMs;
        lowSince = -1L;
        restedAt = -1L;
        restedHigh = true;
    }

    boolean isLithium() {
        return lithium;
    }

    boolean isTripped() {
        return tripped;
    }

    /** For the log: what it goes by right now. */
    String status(long nowMs) {
        if (lastAt < 0) return "";
        return " chargedMin=" + (nowMs - chargedAt) / 60_000L + (lithium ? " lithium" : "")
                + (lowSince < 0 ? "" : " lowMin=" + (nowMs - lowSince) / 60_000L) + (tripped ? " stopped" : "");
    }
}
