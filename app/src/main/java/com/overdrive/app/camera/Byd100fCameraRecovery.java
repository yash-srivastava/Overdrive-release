package com.overdrive.app.camera;

/**
 * BYD100F only: camera recovery that does not fight the car's own 360/reverse view, which opens
 * the same AVMCamera service (#1001). Covers both the default AVMCamera mode and SurfaceTexture
 * mode; every other platform keeps its existing recovery unchanged.
 */
public final class Byd100fCameraRecovery {

    /** After HAL event 8, wait this long to see whether real frames still arrive. */
    public static final long ERROR_VERIFY_MS = 1_000L;
    /** How often a held error restart re-checks the gear and the frames. */
    public static final long REVERSE_RECHECK_MS = 1_000L;
    /** Zero-frame reopens allowed back to back, the same count that triggers the full rebuild. */
    public static final int FREE_ZERO_FRAME_REOPENS = 3;
    /** After those, one zero-frame reopen per this interval until a real frame arrives. */
    public static final long ZERO_FRAME_REOPEN_SPACING_MS = 30_000L;
    /** A watchdog tick whose wall-clock gap exceeds its uptime gap by this much slept. */
    public static final long SLEEP_GAP_MS = 5_000L;

    /** Shared by every camera instance in the process: a full rebuild makes a new one. */
    static final ReopenBudget PROCESS_BUDGET = new ReopenBudget();
    /** Process-wide too: a rebuilt pipeline must not reopen a camera that was stood down. */
    static final StandDown STAND_DOWN = new StandDown();

    private Byd100fCameraRecovery() {
    }

    /** Same scope as the reverse-view gate: a BYD100F unit on an AVMCamera path. */
    public static boolean appliesHere() {
        return ReverseViewCameraGate.appliesHere();
    }

    /**
     * True when a watchdog tick spanned a device sleep (or a forward wall-clock jump), so the
     * wall-clock heartbeat age says nothing about the GL thread.
     */
    static boolean crossedSleep(long wallDeltaMs, long uptimeDeltaMs) {
        return wallDeltaMs - uptimeDeltaMs > SLEEP_GAP_MS;
    }

    /**
     * True while a proven-dead camera is stood down (#1911): no open, reopen, rebuild or
     * com.byd.avc launch until a fresh trigger. Only ever set on BYD100F, so false elsewhere.
     */
    public static boolean isStoodDown() {
        return STAND_DOWN.active();
    }

    /**
     * Reads the live trigger signals and returns why the stand-down just ended, or null while it
     * holds (or when it is not active). Any thread; the decision itself is {@link StandDown#poll}.
     */
    static String pollStandDownResume(long nowMs) {
        if (!STAND_DOWN.active()) return null;
        // #1911: while parked without the opt-in an unlock does not reopen the camera; ACC ON
        // (or a gear change) still ends the stand-down.
        return STAND_DOWN.poll(ReverseViewCameraGate.freshGear(), accOnEdgeMs(), unlockMs(),
                Byd100fParkedSentryGate.allowsUnlockReopenNow(), nowMs);
    }

    /** Starts a stand-down from the live signals; true only for the call that started it. */
    static boolean enterStandDown(long nowMs) {
        return STAND_DOWN.enter(ReverseViewCameraGate.freshGear(), accOnEdgeMs(), unlockMs(), nowMs);
    }

    private static long accOnEdgeMs() {
        try {
            return com.overdrive.app.monitor.AccMonitor.lastAccOnEdgeElapsedMs();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static long unlockMs() {
        try {
            return com.overdrive.app.byd.BydDataCollector.getInstance().lastUnlockEdgeElapsedMs();
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * #1911 (BYD100F, both AVMCamera modes): once the camera is proven dead, OverDrive closes it
     * and leaves it closed until the driver does something that may have brought the car's camera
     * service back: an ACC ON edge, a gear change, or an unlock. Then one normal open runs; if that
     * open dies too, the camera stands down again at once.
     *
     * <p>Before this, a dead camera was reopened every 7-30 s (and rebuilt, with com.byd.avc
     * launched or brought to the front) for as long as it stayed dead, while the car's own 360
     * view was black too. Pure state, all clocks passed in, so it runs in JVM tests.
     */
    static final class StandDown {
        // volatile: read lock-free by every open/launch gate; written under the monitor.
        private volatile boolean active;
        private long sinceMs;
        private long accOnEdgeAtStart;
        private long unlockAtStart;
        private int lastGear;
        private String pendingReason;

        boolean active() {
            return active;
        }

        /**
         * @param freshGear current gear, or a non-gear value when unknown or stale
         * @param accOnEdgeMs elapsedRealtime of the latest ACC OFF-to-ON edge (0 = none)
         * @param unlockMs elapsedRealtime of the latest LOCK-to-UNLOCK change (0 = none)
         * @return true when this call started the stand-down (false if it was already active)
         */
        synchronized boolean enter(int freshGear, long accOnEdgeMs, long unlockMs, long nowMs) {
            if (active) return false;
            active = true;
            sinceMs = nowMs;
            accOnEdgeAtStart = accOnEdgeMs;
            unlockAtStart = unlockMs;
            lastGear = isGear(freshGear) ? freshGear : Integer.MIN_VALUE;
            pendingReason = null;
            return true;
        }

        /**
         * One look at the trigger signals. A trigger seen while the car is in R is remembered
         * and the stand-down ends once R is left: the car's own reverse view keeps the camera.
         * The first trigger seen names the reason.
         *
         * @return the reason the stand-down ended now, or null while it holds
         */
        synchronized String poll(int freshGear, long accOnEdgeMs, long unlockMs, long nowMs) {
            return poll(freshGear, accOnEdgeMs, unlockMs, true, nowMs);
        }

        /**
         * @param unlockReopens false while parked on BYD100F without the opt-in (#1911): an
         *     unlock seen then is consumed without ending the stand-down
         */
        synchronized String poll(int freshGear, long accOnEdgeMs, long unlockMs,
                boolean unlockReopens, long nowMs) {
            if (!active) return null;
            if (accOnEdgeMs > accOnEdgeAtStart) {
                accOnEdgeAtStart = accOnEdgeMs;
                if (pendingReason == null) pendingReason = "ACC ON";
            }
            if (unlockMs > unlockAtStart) {
                unlockAtStart = unlockMs;
                if (pendingReason == null && unlockReopens) pendingReason = "unlock";
            }
            if (isGear(freshGear)) {
                if (isGear(lastGear) && freshGear != lastGear && pendingReason == null) {
                    pendingReason = "gear " + gearName(lastGear) + "->" + gearName(freshGear);
                }
                lastGear = freshGear;
            }
            if (pendingReason == null
                    || freshGear == com.overdrive.app.monitor.GearMonitor.GEAR_R) {
                return null;
            }
            String reason = pendingReason;
            pendingReason = null;
            active = false;
            return reason + " after " + (Math.max(0L, nowMs - sinceMs) / 1000L) + "s";
        }

        private static boolean isGear(int gear) {
            return gear >= com.overdrive.app.monitor.GearMonitor.GEAR_P
                    && gear <= com.overdrive.app.monitor.GearMonitor.GEAR_S;
        }

        private static String gearName(int gear) {
            switch (gear) {
                case com.overdrive.app.monitor.GearMonitor.GEAR_P: return "P";
                case com.overdrive.app.monitor.GearMonitor.GEAR_R: return "R";
                case com.overdrive.app.monitor.GearMonitor.GEAR_N: return "N";
                case com.overdrive.app.monitor.GearMonitor.GEAR_D: return "D";
                case com.overdrive.app.monitor.GearMonitor.GEAR_M: return "M";
                default: return "S";
            }
        }
    }

    /**
     * Spaces out reopens of a camera that keeps delivering zero frames. Reopens of a camera that
     * streamed are never delayed, and the first {@link #FREE_ZERO_FRAME_REOPENS} zero-frame
     * reopens (which drive the full-rebuild escalation) run as before.
     */
    static final class ReopenBudget {
        private volatile int zeroFrameReopens;
        private long lastReopenMs;

        /** Called for every real camera frame; cheap on the frame path. */
        void onGenuineFrame() {
            if (zeroFrameReopens != 0) zeroFrameReopens = 0;
        }

        /**
         * @param noFrameSinceOpen the current open has not delivered a frame
         * @param nowMs monotonic time (elapsedRealtime)
         * @return 0 when the reopen may run now (and is counted), otherwise ms left to wait
         */
        synchronized long delayBeforeReopen(boolean noFrameSinceOpen, long nowMs) {
            if (!noFrameSinceOpen) {
                zeroFrameReopens = 0;
                lastReopenMs = nowMs;
                return 0L;
            }
            if (zeroFrameReopens >= FREE_ZERO_FRAME_REOPENS) {
                long wait = lastReopenMs + ZERO_FRAME_REOPEN_SPACING_MS - nowMs;
                if (wait > 0L) return wait;
            }
            zeroFrameReopens++;
            lastReopenMs = nowMs;
            return 0L;
        }

        int zeroFrameReopens() {
            return zeroFrameReopens;
        }

        /**
         * #1911: the camera is proven dead when the current open has delivered no frame either
         * and {@link #FREE_ZERO_FRAME_REOPENS} zero-frame reopens (the last of which escalates to
         * the full rebuild) already failed since the last real frame.
         */
        boolean provenDead(boolean noFrameSinceOpen) {
            return noFrameSinceOpen && zeroFrameReopens >= FREE_ZERO_FRAME_REOPENS;
        }
    }
}
