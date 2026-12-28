package com.overdrive.app.camera;

/**
 * Whether a live camera HAL rate change took, judged from the frames that arrive, never from
 * {@code setCameraFps}'s return value: DiLink 3 returns false and applies the rate anyway, while
 * some units may refuse every change once a consumer is bound. Fed every frame's capture stamp with
 * the rate last asked; when the asked rate changes, it lets the HAL settle, measures the delivered
 * rate over a couple of seconds and compares it with the rate before the change. Only a lower ask
 * can be refused: load never keeps the delivered rate up, while a busy HAL delivers less than a
 * higher ask (about 14 fps at a 30 ask while driving), so a higher ask that falls short is slow,
 * not refused. A refusal holds for the camera session; a new camera object starts over.
 * GL thread, except {@link #refused()}.
 */
final class HalRateCheck {

    /** SLOW: a higher rate asked and not reached (a busy camera); never held against the camera. */
    enum Verdict { NONE, VERIFIED, REFUSED, SLOW }

    /** Time the HAL gets to apply a new rate before frames count. */
    static final long SETTLE_NS = 400_000_000L;
    /** How long the delivered rate is measured, and the baseline before a change. */
    static final long WINDOW_NS = 2_000_000_000L;
    /** Frames a window needs; a slow camera may take up to {@link #GIVE_UP_NS} to get them. */
    static final int MIN_FRAMES = 8;
    static final long GIVE_UP_NS = SETTLE_NS + 3L * WINDOW_NS;
    /** The delivered rate may be this far from the asked one (a share, or this many fps if more). */
    static final double TOLERANCE = 0.30;
    static final double TOLERANCE_FPS = 2.0;
    /** Share of the expected move (in delivered rate) that counts as the change taking. */
    static final double MOVED = 0.25;

    private static final int RING = 128;

    private final long[] ring = new long[RING];
    private int ringCount;
    private int ringHead;  // index of the next write
    private Object session;
    private volatile boolean refused;
    private int lastAsked;
    private boolean pending;
    private int fromFps;
    private int toFps;
    private double beforeFps;
    private long changeNs;
    private long firstNs;
    private long lastNs;
    private int frames;
    private double deliveredFps;

    /** True when a live change was refused in this camera session (any thread). */
    boolean refused() {
        return refused;
    }

    /** The rate the last judged change asked for. */
    int askedFps() {
        return toFps;
    }

    /** The delivered rate the last verdict saw, one decimal. */
    String deliveredText() {
        return String.format(java.util.Locale.ROOT, "%.1f fps", deliveredFps);
    }

    /**
     * One frame: {@code camera} identifies the camera session, {@code frameNs} is the frame's capture
     * stamp and {@code asked} the rate last asked of the HAL (0 before the camera's first ask).
     * Returns the verdict on the frame that completes a change's measurement, otherwise NONE.
     */
    Verdict frame(Object camera, long frameNs, int asked) {
        if (camera != session) {
            session = camera;
            refused = false;
            pending = false;
            ringCount = 0;
            lastAsked = asked;
        }
        if (ringCount > 0 && frameNs <= ring[(ringHead + RING - 1) % RING]) {
            // A stamp that went backwards: the camera restarted underneath; measure afresh.
            ringCount = 0;
            pending = false;
        }
        if (asked != lastAsked) {
            if (lastAsked > 0 && asked > 0) {
                pending = true;
                fromFps = lastAsked;
                toFps = asked;
                beforeFps = rateBefore(frameNs);
                changeNs = frameNs;
                frames = 0;
            }
            lastAsked = asked;
        }
        push(frameNs);
        if (!pending || frameNs - changeNs < SETTLE_NS) return Verdict.NONE;
        if (frames == 0) firstNs = frameNs;
        lastNs = frameNs;
        frames++;
        boolean full = lastNs - firstNs >= WINDOW_NS && frames >= MIN_FRAMES;
        boolean late = frameNs - changeNs >= GIVE_UP_NS && frames >= 3;
        if (!full && !late) return Verdict.NONE;
        pending = false;
        deliveredFps = (frames - 1) * 1e9 / (double) (lastNs - firstNs);
        Verdict v = judge(fromFps, toFps, beforeFps, deliveredFps);
        if (v == Verdict.REFUSED) refused = true;
        return v;
    }

    /**
     * Whether a change from {@code from} to {@code to} fps took, given the delivered rate before it and
     * after it. NONE when there's nothing to judge (no change, no baseline, no frames). A higher ask
     * that wasn't reached is SLOW, never REFUSED: asking native again couldn't speed up a busy camera.
     */
    static Verdict judge(int from, int to, double before, double after) {
        if (from <= 0 || to <= 0 || from == to || !(after > 0)) return Verdict.NONE;
        double tolerance = Math.max(TOLERANCE * to, TOLERANCE_FPS);
        if (Math.abs(after - to) <= tolerance) return Verdict.VERIFIED;
        if (!(before > 0)) return Verdict.NONE;
        double expected = (double) to / from;
        double moved = after / before;
        if (expected > 1.0) {
            return moved >= 1.0 + MOVED * (expected - 1.0) ? Verdict.VERIFIED : Verdict.SLOW;
        }
        return moved <= 1.0 - MOVED * (1.0 - expected) ? Verdict.VERIFIED : Verdict.REFUSED;
    }

    private void push(long frameNs) {
        ring[ringHead] = frameNs;
        ringHead = (ringHead + 1) % RING;
        if (ringCount < RING) ringCount++;
    }

    /**
     * Delivered rate before {@code nowNs}, from the frames kept: over the last {@link #WINDOW_NS}, or over the last
     * {@link #GIVE_UP_NS} when a slow camera (parked keep-warm at 1 fps) left fewer than three frames in that; 0 when
     * there are still too few.
     */
    private double rateBefore(long nowNs) {
        double r = rateOver(nowNs, WINDOW_NS);
        return r > 0 ? r : rateOver(nowNs, GIVE_UP_NS);
    }

    private double rateOver(long nowNs, long spanNs) {
        int n = 0;
        long newest = 0L;
        long oldest = 0L;
        for (int i = 1; i <= ringCount; i++) {
            long t = ring[(ringHead - i + RING) % RING];
            if (nowNs - t > spanNs) break;
            if (n == 0) newest = t;
            oldest = t;
            n++;
        }
        if (n < 3 || newest <= oldest) return 0.0;
        return (n - 1) * 1e9 / (double) (newest - oldest);
    }
}
