package com.overdrive.app.automation.condition;

/**
 * Hard braking and hard acceleration, from the speed alone: the g is the change in speed over a window of about
 * {@link #WINDOW_MS}, and an episode is one stretch where that g stays past its threshold for {@link #HOLD_MS}.
 *
 * <ul>
 *   <li>Thresholds: braking at or below {@link #DEFAULT_BRAKE_G}, acceleration at or above {@link #DEFAULT_ACCEL_G},
 *   unless the constructor is given others.</li>
 *   <li>The window reaches back to the oldest sample inside it (the one before it when it holds no other), and a
 *   g is only worked out over at least {@link #MIN_SPAN_MS}. So the speed's own jitter (a couple of km/h between
 *   readings) stays far below either threshold, whatever the sample rate.</li>
 *   <li>An episode ends once the g has been back inside its threshold for {@link #END_MS}, when the g turns past the
 *   other threshold, or at a gap. Then {@link #feed} returns its peak, once: negative for braking, positive for
 *   acceleration.</li>
 *   <li>A gap of more than {@link #MAX_GAP_MS} between samples (or the clock going back) starts afresh: the change
 *   across a gap is not a reading. An episode that had already qualified is still reported, unless the gap is
 *   longer than {@link #STALE_MS}.</li>
 * </ul>
 *
 * <p>Pure: every time is passed in, so it runs in a plain JVM test. One thread at a time.
 */
public final class HardMotionDetector {
    /** Hard braking: a g at or below this (negative: slowing down). */
    public static final double DEFAULT_BRAKE_G = -0.45;
    /** Hard acceleration: a g at or above this. */
    public static final double DEFAULT_ACCEL_G = 0.35;

    /** How far back the speed change is measured. */
    static final long WINDOW_MS = 600L;
    /** The shortest stretch a g is worked out over. */
    static final long MIN_SPAN_MS = 400L;
    /** How long the g must stay past its threshold to count. */
    static final long HOLD_MS = 300L;
    /** How long the g must stay back inside its threshold for an episode to end. */
    static final long END_MS = 300L;
    /** A longer gap between samples starts afresh. */
    static final long MAX_GAP_MS = 1_000L;
    /** An episode cut short by a gap longer than this (the poll stopped, say) is not reported at all. */
    static final long STALE_MS = 10_000L;

    static final double STANDARD_GRAVITY = 9.80665;

    /** Samples kept: the window's, plus the one before it (a poll every 50 ms fits). */
    private static final int CAPACITY = 16;

    private final double brakeG;
    private final double accelG;

    private final long[] times = new long[CAPACITY];
    private final double[] speeds = new double[CAPACITY];
    private int first;
    private int count;
    private long lastTime = Long.MIN_VALUE;

    /** The direction of the stretch past a threshold: -1 braking, 1 accelerating, 0 none. */
    private int runDirection;
    /** When the stretch's first g was worked out. */
    private long runStart;
    /** The stretch has stayed past its threshold for {@link #HOLD_MS}: it is an episode. */
    private boolean held;
    /** The stretch's g furthest past the threshold. */
    private double peak;
    /** While an episode is ending: when its g came back inside the threshold; -1 otherwise. */
    private long insideSince = -1L;

    /** With the default thresholds. */
    public HardMotionDetector() {
        this(DEFAULT_BRAKE_G, DEFAULT_ACCEL_G);
    }

    /**
     * @param brakeG the braking threshold, a negative g
     * @param accelG the acceleration threshold, a positive g
     */
    public HardMotionDetector(double brakeG, double accelG) {
        if (!(brakeG < 0) || !(accelG > 0)) throw new IllegalArgumentException("brakeG < 0 < accelG");
        this.brakeG = brakeG;
        this.accelG = accelG;
    }

    /**
     * Takes one speed reading at {@code tMs} (any monotonic clock, in ms).
     *
     * @return the peak g of an episode that ended with this reading (negative braking, positive acceleration), once
     *     per episode; null otherwise. A speed that is not a reading (NaN, infinite, negative) is skipped.
     */
    public Double feed(double speedKmh, long tMs) {
        if (Double.isNaN(speedKmh) || Double.isInfinite(speedKmh) || speedKmh < 0) return null;
        Double ended = null;
        if (lastTime != Long.MIN_VALUE) {
            if (tMs == lastTime) return null;
            if (tMs < lastTime || tMs - lastTime > MAX_GAP_MS) {
                // An episode that qualified before the gap still counts, unless the gap makes it old news.
                ended = held && tMs > lastTime && tMs - lastTime <= STALE_MS ? peak : null;
                reset();
            }
        }
        add(tMs, speedKmh);
        Double g = gNow(tMs);
        if (g == null) return ended;
        Double episode = step(g, tMs);
        return episode != null ? episode : ended;
    }

    /** Forgets every sample and any stretch in progress. */
    public void reset() {
        first = 0;
        count = 0;
        lastTime = Long.MIN_VALUE;
        endRun();
    }

    // ── The window ───────────────────────────────────────────────────────────────────────────────────────────

    private void add(long t, double kmh) {
        if (count == CAPACITY) {
            first = (first + 1) % CAPACITY;
            count--;
        }
        int at = (first + count) % CAPACITY;
        times[at] = t;
        speeds[at] = kmh;
        count++;
        lastTime = t;
        // Keep the window's samples and the newest one before it.
        while (count > 2 && times[(first + 1) % CAPACITY] <= t - WINDOW_MS) {
            first = (first + 1) % CAPACITY;
            count--;
        }
    }

    /** The g over the window ending at the newest sample, or null when it spans less than {@link #MIN_SPAN_MS}. */
    private Double gNow(long t) {
        if (count < 2) return null;
        int newest = (first + count - 1) % CAPACITY;
        // The oldest sample inside the window, else (none but the newest) the one before it.
        int ref = first;
        if (times[ref] < t - WINDOW_MS) {
            int next = (first + 1) % CAPACITY;
            if (next != newest) ref = next;
        }
        long span = t - times[ref];
        if (span < MIN_SPAN_MS) return null;
        double dv = (speeds[newest] - speeds[ref]) / 3.6;
        return dv / (span / 1000.0) / STANDARD_GRAVITY;
    }

    // ── Episodes ─────────────────────────────────────────────────────────────────────────────────────────────

    /** Takes one g; returns an episode's peak when this g ends it. */
    private Double step(double g, long t) {
        int direction = g <= brakeG ? -1 : g >= accelG ? 1 : 0;
        if (runDirection != 0 && direction == runDirection) {
            if (Math.abs(g) > Math.abs(peak)) peak = g;
            insideSince = -1L;
            if (!held && t - runStart >= HOLD_MS) held = true;
            return null;
        }
        Double ended = null;
        if (runDirection != 0) {
            if (!held) {
                endRun();
            } else if (direction == 0) {
                if (insideSince < 0) insideSince = t;
                if (t - insideSince < END_MS) return null;
                ended = peak;
                endRun();
            } else {
                // Straight past the other threshold: this episode is over, and the next one starts here.
                ended = peak;
                endRun();
            }
        }
        if (direction != 0) {
            runDirection = direction;
            runStart = t;
            peak = g;
        }
        return ended;
    }

    private void endRun() {
        runDirection = 0;
        held = false;
        peak = 0;
        insideSince = -1L;
    }
}
