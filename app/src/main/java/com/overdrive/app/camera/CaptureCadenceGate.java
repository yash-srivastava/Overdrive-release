package com.overdrive.app.camera;

/**
 * Picks evenly spaced frames, by capture time, from a camera running at its native
 * rate. BYD's in-server rate limiter drops frames unevenly (33/67/100/133 ms gaps at
 * a 15 fps request), so the HAL is left at its native rate and this gate decimates
 * instead: at 15 fps from 30 it keeps every second frame. A frame may land up to a
 * quarter interval early, so the average rate stays on target. When the camera skips
 * the frame that was due (it delivers ~26 of 30 fps on DiLink 3), the cadence restarts
 * from the late frame taken instead, so a skip costs one 100 ms gap rather than a
 * 100 ms + 33 ms pair. Camera thread only.
 */
final class CaptureCadenceGate {

    /** Lowest target this gate handles; lower rates keep the HAL limiter (parked idle). */
    static final int MIN_FPS = 8;
    /** The camera's capture rate (also what the HAL is asked for while the gate is active). */
    static final int NATIVE_FPS = 30;
    private static final long SOURCE_PERIOD_NS = 1_000_000_000L / NATIVE_FPS;

    private long nextDueNs;
    private long lastFrameNs;
    private int lastFps;
    private long admitted;
    private long dropped;

    /** True when a target of {@code fps} is decimated here rather than by the HAL. */
    static boolean handles(int fps) {
        return fps >= MIN_FPS && fps < NATIVE_FPS;
    }

    /** @return true when the frame captured at {@code frameNs} should be used. */
    boolean admit(long frameNs, int fps) {
        if (!handles(fps)) {
            admitted++;
            return true;
        }
        if (fps != lastFps || frameNs <= lastFrameNs) {
            // New rate, or a stamp that went backwards (camera restart): start over.
            lastFps = fps;
            nextDueNs = 0L;
        }
        lastFrameNs = frameNs;
        long intervalNs = 1_000_000_000L / fps;
        if (nextDueNs != 0L && frameNs < nextDueNs - intervalNs / 4L) {
            dropped++;
            return false;
        }
        // Latest an on-cadence frame can be; anything later means the due frame was skipped.
        long skippedAfterNs = SOURCE_PERIOD_NS - intervalNs / 4L + SOURCE_PERIOD_NS / 4L;
        nextDueNs = (nextDueNs == 0L || frameNs - nextDueNs > skippedAfterNs)
                ? frameNs + intervalNs
                : nextDueNs + intervalNs;
        admitted++;
        return true;
    }

    void reset() {
        nextDueNs = 0L;
        lastFrameNs = 0L;
        lastFps = 0;
    }

    /** Returns {admitted, dropped} since the last call and resets both. */
    long[] drainCounts() {
        long[] out = {admitted, dropped};
        admitted = 0L;
        dropped = 0L;
        return out;
    }
}
