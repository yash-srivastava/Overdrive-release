package com.overdrive.app.camera.rearview;

/**
 * The pure part of {@link ReverseRearView}: from the gear, BYD's own camera view, the camera's frames and what else is
 * on the screen, whether the rear view shows now. Every time is passed in (uptime ms), so it runs in a plain JVM test.
 *
 * <ul>
 *   <li>BYD's view comes first: the rear view waits {@link #AFTER_BYD_MS} after it came up, or {@link #WITHOUT_BYD_MS}
 *   after the shift into R when BYD's view isn't seen.</li>
 *   <li>It shows moving pictures only: it waits for {@link #FRESH_FRAMES} frames within {@link #FRESH_MS}, and hides
 *   once the last one is {@link #FROZEN_MS} old, since a still picture behind a moving car is worse than none.</li>
 *   <li>A blind-spot card or camera view on the same screen goes first.</li>
 * </ul>
 */
final class ReverseRearViewRules {
    static final long AFTER_BYD_MS = 400L;
    static final long WITHOUT_BYD_MS = 2_500L;
    static final long FROZEN_MS = 800L;
    static final int FRESH_FRAMES = 3;
    static final long FRESH_MS = 800L;

    enum Verdict { NOT_IN_R, OFF, BYD_FIRST, COVERED, NO_PICTURE, SHOW }

    /** What the car, the camera and the screen look like now. */
    static final class Look {
        /** Turned on, with ACC on, and no hidden Service Mode visit. */
        boolean on;
        /** Since when BYD's camera view is up, or -1. */
        long bydSince = -1L;
        /** The view has a layer on the running camera. */
        boolean ready;
        /** A blind-spot card or camera view is on this screen. */
        boolean covered;
        /** Camera frames so far, and when the last one came. */
        long frames;
        long lastFrameAt;
    }

    private long rSince = -1L;
    /** BYD had its time in this stretch in R. */
    private boolean due;
    private boolean shown;
    private long shownAt;
    /** The latest looks at the frame counter, as a ring. */
    private final long[] sampleAt = new long[12];
    private final long[] sampleFrames = new long[12];
    private int samples;

    /** The gear at {@code now}: in R or not. */
    void gear(boolean r, long now) {
        if (r == (rSince >= 0L)) return;
        rSince = r ? now : -1L;
        due = false;
        shown = false;
        samples = 0;
    }

    boolean inR() {
        return rSince >= 0L;
    }

    /** How long the car has been in R, 0 when it isn't. */
    long inRFor(long now) {
        return rSince < 0L ? 0L : now - rSince;
    }

    /** The view would show if it had moving pictures: the camera should deliver at a viewing rate. */
    boolean wantsFrames() {
        return rSince >= 0L && due;
    }

    Verdict decide(long now, Look l) {
        if (rSince < 0L) return hide(Verdict.NOT_IN_R);
        sampleAt[samples % sampleAt.length] = now;
        sampleFrames[samples % sampleAt.length] = l.frames;
        samples++;
        if (!l.on) return hide(Verdict.OFF);
        if (!due) {
            long from = l.bydSince >= 0L ? Math.max(l.bydSince, rSince) + AFTER_BYD_MS : rSince + WITHOUT_BYD_MS;
            if (now < from) return hide(Verdict.BYD_FIRST);
            due = true;
        }
        if (l.covered) return hide(Verdict.COVERED);
        if (!l.ready) return hide(Verdict.NO_PICTURE);
        if (shown) {
            return now - Math.max(l.lastFrameAt, shownAt) <= FROZEN_MS ? Verdict.SHOW : hide(Verdict.NO_PICTURE);
        }
        if (!fresh(now, l.frames)) return Verdict.NO_PICTURE;
        shown = true;
        shownAt = now;
        return Verdict.SHOW;
    }

    private Verdict hide(Verdict why) {
        shown = false;
        return why;
    }

    /** At least {@link #FRESH_FRAMES} frames came since the oldest look within {@link #FRESH_MS}. */
    private boolean fresh(long now, long frames) {
        for (int i = Math.max(0, samples - sampleAt.length); i < samples; i++) {
            int k = i % sampleAt.length;
            if (now - sampleAt[k] <= FRESH_MS) return frames - sampleFrames[k] >= FRESH_FRAMES;
        }
        return false;
    }
}
