package com.overdrive.app.camera;

/**
 * Picks evenly spaced frames, by capture time, from a camera running at its native
 * rate. BYD's in-server rate limiter drops frames unevenly (33/67/100/133 ms gaps at
 * a 15 fps request), so the HAL is left at its native rate and this gate decimates
 * instead: at 15 fps from 30 it keeps every second frame. A frame may land up to a
 * quarter interval early, so the average rate stays on target.
 *
 * <p>A late frame (the camera skipped the one that was due) either keeps the target's
 * time grid or restarts the cadence from itself, whichever spaces frames better:
 * <ul>
 * <li>Where a frame three quarters of an interval after the last can come before its
 * slot (8 fps from 30: a 100 ms gap where 125 ms is due), later frames repay the
 * lateness, so the grid stays and the cadence catches up. No frame ever comes closer
 * than that floor, so nothing bunches. While driving, BYD's HAL delivers only
 * 13-23 fps, unevenly; restarting from every late frame lost most of a slot each
 * time (about 7 of 8 fps).</li>
 * <li>Where the floor is a whole interval (10 or 15 fps from 30), lateness can't be
 * repaid without a 33 ms gap, so the cadence restarts from the late frame instead
 * (PR #1782): a skip costs one 100 ms gap rather than a 100 ms + 33 ms pair. These
 * rates already keep the most frames that can be kept with no gap under the floor.</li>
 * </ul>
 * Slots that went by with no frame at all are never owed: no burst after a gap.
 *
 * <p>Below {@link #MIN_FPS} (parked idle, 5 fps) the HAL limiter paces the camera itself and
 * {@link #admit} passes every frame; {@link #admitAnyRate} paces one consumer (the recorder) on
 * the same grid and floor there. A frame may come at most a quarter interval early, but never a
 * whole camera frame early: at 7 fps and below a quarter interval reaches one ({@link #earlyNs}).
 * Camera thread only.
 */
final class CaptureCadenceGate {

    /** Lowest target this gate handles; lower rates keep the HAL limiter (parked idle). */
    static final int MIN_FPS = 8;
    /** The camera's capture rate (also what the HAL is asked for while the gate is active). */
    static final int NATIVE_FPS = 30;
    private static final long SOURCE_PERIOD_NS = 1_000_000_000L / NATIVE_FPS;
    /** Capture stamps wobble by a millisecond or two; the floor and the repay test allow this much. */
    private static final long STAMP_SLACK_NS = SOURCE_PERIOD_NS / 8L;

    private long nextDueNs;
    private long lastFrameNs;
    private long lastUsedNs;
    private int lastFps;
    private boolean keepsGrid;
    private long admitted;
    private long dropped;
    private long caughtUp;

    /**
     * Whether even cadence (the HAL at {@link #NATIVE_FPS}, this gate picking frames) applies now: on the legacy path
     * ({@code evenCadence}) only while the recorder lane draws or a clip records, so recordings keep their grid; always
     * when the saving is switched off ({@code optHalTarget} false). Views that record nothing ask the HAL for their target.
     */
    static boolean evenNow(boolean evenCadence, boolean optHalTarget, boolean recorderLane, boolean clipRecording) {
        return evenCadence && (!optHalTarget || recorderLane || clipRecording);
    }

    /** Rate to ask the HAL for at a target of {@code fps}: native while even cadence applies to a target this gate handles. */
    static int halFps(boolean evenNow, int fps) {
        return evenNow && handles(fps) ? NATIVE_FPS : fps;
    }

    /** True when a target of {@code fps} is decimated here rather than by the HAL. */
    static boolean handles(int fps) {
        return fps >= MIN_FPS && fps < NATIVE_FPS;
    }

    /** No two frames closer than this at {@code intervalNs}: three quarters of the interval, less stamp wobble. */
    static long floorNs(long intervalNs) {
        return intervalNs - intervalNs / 4L - STAMP_SLACK_NS;
    }

    /**
     * How early a frame may come before its slot: a quarter interval, but never a whole camera
     * frame. At 7 fps and below a quarter interval is a camera frame or more, so the frame one
     * period before the due one would pass (a 167 ms gap where 200 ms is due at 5 fps); there the
     * allowance stops one stamp wobble short of a camera frame. 8-29 fps keep the quarter.
     */
    static long earlyNs(long intervalNs) {
        long quarterNs = intervalNs / 4L;
        return quarterNs < SOURCE_PERIOD_NS ? quarterNs : SOURCE_PERIOD_NS - STAMP_SLACK_NS;
    }

    /**
     * True when the grid stays through a late frame at {@code fps}: the first camera period
     * multiple at or past the floor is shorter than the interval, so frames at the floor repay
     * lateness (8, 9, 11-14 and 21-26 fps from 30). False at 10, 15-20 and 27-29 fps.
     */
    static boolean keepsGrid(int fps) {
        long intervalNs = 1_000_000_000L / fps;
        long periods = (floorNs(intervalNs) + SOURCE_PERIOD_NS - 1L) / SOURCE_PERIOD_NS;
        return intervalNs - periods * SOURCE_PERIOD_NS >= STAMP_SLACK_NS;
    }

    /** @return true when the frame captured at {@code frameNs} should be used. */
    boolean admit(long frameNs, int fps) {
        if (!handles(fps)) {
            admitted++;
            return true;
        }
        return pace(frameNs, fps);
    }

    /**
     * Like {@link #admit} at any target under the native rate, below {@link #MIN_FPS} too, where
     * the HAL limiter paces the camera (about 6 fps, 133-200 ms apart, at a 5 fps ask) and every
     * frame still reaches the other consumers. The recorder takes its frames through this there.
     */
    boolean admitAnyRate(long frameNs, int fps) {
        if (fps <= 0 || fps >= NATIVE_FPS) {
            admitted++;
            return true;
        }
        return pace(frameNs, fps);
    }

    private boolean pace(long frameNs, int fps) {
        if (fps != lastFps || frameNs <= lastFrameNs) {
            // New rate, or a stamp that went backwards (camera restart): start over.
            lastFps = fps;
            keepsGrid = keepsGrid(fps);
            nextDueNs = 0L;
        }
        lastFrameNs = frameNs;
        long intervalNs = 1_000_000_000L / fps;
        long earlyNs = earlyNs(intervalNs);
        if (nextDueNs != 0L && (frameNs < nextDueNs - earlyNs
                || (keepsGrid && frameNs - lastUsedNs < floorNs(intervalNs)))) {
            dropped++;
            return false;
        }
        // Latest an on-cadence frame can be; anything later means the due frame was skipped.
        long skippedAfterNs = SOURCE_PERIOD_NS - earlyNs + SOURCE_PERIOD_NS / 4L;
        long lateNs = frameNs - nextDueNs;
        if (nextDueNs == 0L) {
            nextDueNs = frameNs + intervalNs;
        } else if (!keepsGrid) {
            nextDueNs = lateNs > skippedAfterNs ? frameNs + intervalNs : nextDueNs + intervalNs;
        } else {
            nextDueNs += intervalNs;
            // Slots that went by without a frame are not owed: at most part of one is.
            long behindNs = frameNs - nextDueNs - floorNs(intervalNs);
            if (behindNs >= 0L) nextDueNs += (behindNs / intervalNs + 1L) * intervalNs;
            if (lateNs > skippedAfterNs) caughtUp++;
        }
        lastUsedNs = frameNs;
        admitted++;
        return true;
    }

    void reset() {
        nextDueNs = 0L;
        lastFrameNs = 0L;
        lastUsedNs = 0L;
        lastFps = 0;
    }

    /**
     * Returns {admitted, dropped, late frames the grid kept} since the last call and resets
     * them. The last counts the late frames after which the cadence used to restart.
     */
    long[] drainCounts() {
        long[] out = {admitted, dropped, caughtUp};
        admitted = 0L;
        dropped = 0L;
        caughtUp = 0L;
        return out;
    }
}
