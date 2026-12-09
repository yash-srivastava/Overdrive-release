package com.overdrive.app.camera;

import androidx.annotation.Nullable;

import com.overdrive.app.monitor.GearMonitor;

import java.util.Locale;

/**
 * The pure part of {@link BydCameraViewWatch}: from the gear changes and what is seen of BYD's camera view
 * ({@code com.byd.avc}), which lines to log after the car leaves R, and when to look next. Every input is passed in
 * (uptime and wall-clock ms), so it runs in a plain JVM test.
 *
 * <p>BYD's camera app closes its view by itself at 10 km/h or in P, unless it treats the view as opened by hand (see
 * the reverse-camera-exit report). After each gear change out of R this looks at the view every {@link #POLL_MS}, for a
 * minute at most and only until it closes, and logs:
 * <ul>
 *   <li>one line at +10, +30 and +60 s while the view is still up;</li>
 *   <li>one line when it closes, with how long after R that was (once per R exit; past the minute, the next gear change
 *   looks once more);</li>
 *   <li>one line at +10 s when the view was never seen since R began, so a car whose signals don't work shows that.</li>
 * </ul>
 * Each line ends with what OverDrive did since R ({@link BydCameraViewActions}) and, from the events log, what BYD's
 * camera app did ({@link BydCameraViewLog}). Nothing is looked at outside those windows.
 */
final class BydCameraViewTimeline {
    static final int UNKNOWN = 0;
    static final int UP = 1;
    static final int DOWN = 2;

    /** When, after R ends, a view still up is logged. */
    static final long[] SAMPLES_MS = {10_000L, 30_000L, 60_000L};
    /** How often the view is looked at in the minute after R, until it closes. */
    static final long POLL_MS = 1_000L;
    /**
     * BYD's events log is read from this long before R was heard: the gear is polled, and BYD's own gear rule creates
     * its view first (0.3 s before OverDrive heard R on the Seal, 2026-12-04 16:29:26.9).
     */
    static final long LOG_LEAD_MS = 2_000L;

    /** What the watch gives and does for the timeline. */
    interface Out {
        void line(String text);

        /** The speed now in km/h, NaN when unknown. Asked only for a line. */
        double speedKmh();

        /** BYD's camera app in the events log since {@code sinceWallMs}, in a few words, times relative to {@code exitWallMs}. */
        String bydLog(long sinceWallMs, long exitWallMs);
    }

    /** One look at the view. The watch fills one and reuses it. */
    static final class Look {
        /** The package on top of display 0, null when unreadable. */
        @Nullable String topPkg;
        /** {@code sys.byd.pano_start} ("" when unset), null when unreadable. */
        @Nullable String panoStart;
        /** {@link BydCameraViewActions} now. */
        final int[] counts = new int[BydCameraViewActions.COUNT];
    }

    /** The view from a look: the task on top decides; BYD's property when the tasks can't be read. */
    static int viewOf(Look look) {
        if (look.topPkg != null) return BydCameraViewLog.PACKAGE.equals(look.topPkg) ? UP : DOWN;
        if ("1".equals(look.panoStart)) return UP;
        if ("0".equals(look.panoStart)) return DOWN;
        return UNKNOWN;
    }

    private final Out out;

    private int gear = -1;
    private boolean inR;
    private long rWall;
    private final int[] base = new int[BydCameraViewActions.COUNT];
    /** The view was up at a look since R began. */
    private boolean seen;
    /** An R exit whose close is not logged yet. */
    private boolean open;
    /** ... still within its minute of looks. */
    private boolean looking;
    private long exitAt;
    private long exitWall;
    private int exitTo;
    private int nextSample;
    private long nextLookAt = -1L;

    BydCameraViewTimeline(Out out) {
        this.out = out;
    }

    /** When to look next (uptime ms), or -1: nothing until the next gear change. */
    long nextLookAt() {
        return nextLookAt;
    }

    /** A gear change as heard at {@code now}, with a look taken then. Repeats of the same gear are ignored. */
    void gear(int to, long now, long wall, Look look) {
        if (to == gear) return;
        int from = gear;
        gear = to;
        int view = viewOf(look);
        if (to == GearMonitor.GEAR_R) {
            inR = true;
            rWall = wall;
            System.arraycopy(look.counts, 0, base, 0, base.length);
            seen = view == UP;
            open = false;
            looking = false;
            nextLookAt = -1L;
            return;
        }
        if (from != GearMonitor.GEAR_R) {
            if (open && looking) {
                look(now, wall, look);
            } else if (open && view == DOWN && seen) {
                // Past its minute: this change is the next chance to see it gone.
                log("closed by " + ((now - exitAt) / 1000L) + " s after R -> " + gearName(exitTo)
                        + " (seen at the change to " + gearName(to) + ")", look);
                open = false;
            }
            return;
        }
        inR = false;
        exitAt = now;
        exitWall = wall;
        exitTo = to;
        nextSample = 0;
        open = true;
        looking = true;
        if (view == UP) seen = true;
        if (view == DOWN && seen) {
            // P closes it at once, often before the polled gear says the car left R.
            closed(now, look);
            return;
        }
        nextLookAt = Math.min(now + POLL_MS, exitAt + SAMPLES_MS[0]);
    }

    /** A look on the schedule ({@link #nextLookAt}), or at any other time. */
    void look(long now, long wall, Look look) {
        int view = viewOf(look);
        if (inR) {
            if (view == UP) seen = true;
            return;
        }
        if (!open || !looking) return;
        if (view == UP) seen = true;
        if (view == DOWN && seen) {
            closed(now, look);
            return;
        }
        if (nextSample < SAMPLES_MS.length && now - exitAt >= SAMPLES_MS[nextSample]) {
            // One line however many samples a late look covers.
            while (nextSample < SAMPLES_MS.length && now - exitAt >= SAMPLES_MS[nextSample]) nextSample++;
            if (view == UP) {
                log("still up " + ((now - exitAt) / 1000L) + " s after " + transition(), look);
            } else if (!seen) {
                log("not seen since R (" + transition() + " " + ((now - exitAt) / 1000L) + " s ago)", look);
                stop();
                return;
            }
        }
        if (nextSample >= SAMPLES_MS.length) {
            looking = false;
            nextLookAt = -1L;
            return;
        }
        nextLookAt = Math.min(now + POLL_MS, exitAt + SAMPLES_MS[nextSample]);
    }

    private void closed(long now, Look look) {
        log(String.format(Locale.US, "closed %.1f s after %s", (now - exitAt) / 1000.0, transition()), look);
        stop();
    }

    private void stop() {
        open = false;
        looking = false;
        nextLookAt = -1L;
    }

    /** "R -> D", with the gear now when it has changed since: "R -> D (now P)". */
    private String transition() {
        String t = "R -> " + gearName(exitTo);
        return gear != exitTo ? t + " (now " + gearName(gear) + ")" : t;
    }

    private void log(String what, Look look) {
        double speed = out.speedKmh();
        StringBuilder b = new StringBuilder(240).append("BYD camera view ").append(what).append(" at ")
                .append(Double.isNaN(speed) ? "an unknown speed" : Math.round(speed) + " km/h")
                .append(" (top ").append(look.topPkg != null ? look.topPkg : "unreadable")
                .append(", sys.byd.pano_start=")
                .append(look.panoStart == null ? "unreadable" : look.panoStart.isEmpty() ? "unset" : look.panoStart)
                .append("; BYD log since R: ").append(out.bydLog(rWall - LOG_LEAD_MS, exitWall))
                .append(") — since R: BYD-bar writes ").append(since(look, BydCameraViewActions.BAR_WRITES))
                .append(", AVC launches ").append(since(look, BydCameraViewActions.AVC_LAUNCHES))
                .append(", view keys ").append(since(look, BydCameraViewActions.VIEW_KEYS))
                .append(", camera opens ").append(since(look, BydCameraViewActions.CAMERA_OPENS));
        out.line(b.toString());
    }

    /** P, R, N, D, M, S; the number for anything else. */
    static String gearName(int g) {
        switch (g) {
            case GearMonitor.GEAR_P: return "P";
            case GearMonitor.GEAR_R: return "R";
            case GearMonitor.GEAR_N: return "N";
            case GearMonitor.GEAR_D: return "D";
            case GearMonitor.GEAR_M: return "M";
            case GearMonitor.GEAR_S: return "S";
            default: return Integer.toString(g);
        }
    }

    private int since(Look look, int which) {
        return look.counts[which] - base[which];
    }
}
