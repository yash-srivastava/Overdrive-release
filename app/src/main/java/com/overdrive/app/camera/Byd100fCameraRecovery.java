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

    /**
     * AVMCamera events 3 and 5 (#1911). No constant names them in the vendor stubs; in the field
     * logs they arrive together, about 5-10 times a second, from the moment the camera stream
     * stops delivering video until it is closed. Parked on BYD100F they mark the car powering the
     * AVM cameras down (about 5 min after switch-off, or at once when the cameras are already
     * off); at ACC ON they also flood while the cameras are still dark, which this file leaves to
     * the normal recovery.
     */
    public static final int EVENT_NO_VIDEO_A = 3;
    public static final int EVENT_NO_VIDEO_B = 5;
    /** After event 3/5 while parked, frames this long after it mean the camera is still alive. */
    public static final long POWER_DOWN_VERIFY_MS = 1_500L;
    /** Logged once per parked cycle, when the power-down stand-down starts. */
    public static final String POWER_DOWN_LOG = "BYD100F: car powered the cameras down while"
            + " parked (event 3/5) — camera closed until ACC on (#1911)";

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
        // (or a gear change) still ends the stand-down. A power-down stand-down ignores unlocks.
        String reason = STAND_DOWN.poll(ReverseViewCameraGate.freshGear(), accOnEdgeMs(),
                unlockMs(), Byd100fParkedSentryGate.allowsUnlockReopenNow(), nowMs);
        if (reason != null) clearMarker();
        return reason;
    }

    /** Starts a stand-down from the live signals; true only for the call that started it. */
    static boolean enterStandDown(long nowMs) {
        return STAND_DOWN.enter(ReverseViewCameraGate.freshGear(), accOnEdgeMs(), unlockMs(), nowMs);
    }

    /** True for the AVMCamera events that mark a stream with no video (3 and 5). */
    public static boolean isNoVideoEvent(int eventType) {
        return eventType == EVENT_NO_VIDEO_A || eventType == EVENT_NO_VIDEO_B;
    }

    /**
     * The trigger decision (#1911): event 3/5 on a BYD100F while ACC is confirmed OFF. ACC ON
     * (or not known yet) keeps the existing recovery, so driving behaviour is unchanged.
     *
     * @param applies {@link #appliesHere()}
     * @param accOffHint admitted ACC state: TRUE parked, FALSE ACC ON, null not known
     */
    static boolean isParkedPowerDownEvent(boolean applies, Boolean accOffHint, int eventType) {
        return applies && Boolean.TRUE.equals(accOffHint) && isNoVideoEvent(eventType);
    }

    /** True while the camera is held closed because the car powered the cameras down. */
    public static boolean isPoweredDown() {
        return STAND_DOWN.powerDown();
    }

    /**
     * Starts (or turns an active stand-down into) the power-down stand-down and persists it for
     * a daemon restart. True only for the call that started it; the caller logs
     * {@link #POWER_DOWN_LOG} then.
     *
     * <p>Only ACC ON (or a gear change, which needs it) ends it, even with the parked opt-in
     * on. An unlock does not: the cameras stay powered down while ACC is off, and opening a
     * powered-down camera is what kills the vendor camera provider. In the 10 Dec log an unlock
     * after a parked stall reopened the camera and got no frames. The owner at the car switches
     * on within seconds, and the car powers the cameras up for that.
     */
    static boolean enterPowerDown(long nowMs) {
        if (!STAND_DOWN.enterPowerDown(ReverseViewCameraGate.freshGear(), accOnEdgeMs(),
                unlockMs(), nowMs)) {
            return false;
        }
        writeMarker();
        return true;
    }

    /** {@link #noVideoAction} results. */
    static final int NO_VIDEO_IGNORE = 0;
    static final int NO_VIDEO_VERIFY = 1;
    static final int NO_VIDEO_CLOSE_NOW = 2;

    /**
     * What a no-video event does (#1911). Not a parked power-down event, or already powered
     * down: nothing (the existing recovery). Parked with the Sentry opt-in on: close at once,
     * no frame check (12 Dec log: frames kept arriving after the first event 3/5, the camera
     * streamed 66 s through the car's power-down and the next ACC ON open got HAL event 8).
     * Parked without the opt-in: the #2133 check (close unless frames arrive within
     * {@link #POWER_DOWN_VERIFY_MS}).
     */
    static int noVideoAction(boolean parkedPowerDownEvent, boolean alreadyPoweredDown,
            boolean optIn) {
        if (!parkedPowerDownEvent || alreadyPoweredDown) return NO_VIDEO_IGNORE;
        return optIn ? NO_VIDEO_CLOSE_NOW : NO_VIDEO_VERIFY;
    }

    /**
     * The parked Sentry window decision from the live signals ({@link Byd100fParkedWindow}).
     * Cheap when ACC is ON or the opt-in is off; persists this cycle's ACC-off edge the first
     * time it is seen. Any thread.
     */
    static int parkedWindowNow(long nowMs) {
        if (!appliesHere()) return Byd100fParkedWindow.NOT_GATED;
        Boolean accOff = admittedAccOffHint();
        if (!Boolean.TRUE.equals(accOff)) return Byd100fParkedWindow.NOT_GATED;
        if (!Byd100fParkedSentryGate.isOptedIn()) return Byd100fParkedWindow.NOT_GATED;
        long offEdge = parkedOffEdgeMs(nowMs);
        if (accCameOnSince(offEdge)) return Byd100fParkedWindow.NOT_GATED;  // ACC ON pending
        // #1911: with the MCU-only keep-awake the car kept its cameras powered for days of parks,
        // two nights included, so the opt-in runs without the 4-min cap. The power-down hold
        // (events 3/5) still closes the camera if the car powers them down.
        return Byd100fParkedWindow.decision(true, accOff, true, true, offEdge, nowMs);
    }

    private static final Byd100fParkedSentryGate.OncePerCycle NO_LIMIT_LOG_ONCE =
            new Byd100fParkedSentryGate.OncePerCycle();

    /**
     * True the first time in this parked cycle that the opt-in runs without the cap; the caller
     * logs {@link Byd100fParkedWindow#NO_LIMIT_LOG} then. Keyed on the camera daemon's ACC-off
     * edge (one line per process when it is unknown).
     */
    static boolean shouldLogNoTimeLimit() {
        return NO_LIMIT_LOG_ONCE.first(inProcessOffEdgeMs());
    }

    /**
     * True when AccMonitor already saw an ACC ON after this parked cycle's switch-off (see
     * {@link Byd100fParkedWindow#accOnSinceSwitchOff}): no parked hold may start now.
     */
    static boolean accCameOnSinceSwitchOff(long nowMs) {
        return accCameOnSince(parkedOffEdgeMs(nowMs));
    }

    private static boolean accCameOnSince(long offEdgeMs) {
        long monitorOff;
        try {
            monitorOff = com.overdrive.app.monitor.AccMonitor.lastAccOffEdgeElapsedMs();
        } catch (Throwable t) {
            monitorOff = 0L;
        }
        return Byd100fParkedWindow.accOnSinceSwitchOff(accOnEdgeMs(), offEdgeMs, monitorOff);
    }

    /** Ms left in the parked window (0 when over or not known). */
    static long parkedWindowRemainingMs(long nowMs) {
        return Byd100fParkedWindow.remainingMs(parkedOffEdgeMs(nowMs), nowMs);
    }

    private static final Object WINDOW_LOCK = new Object();
    private static long windowPersistedEdgeMs;
    private static boolean windowRecordLoaded;
    private static String windowRecordBootId;
    private static long windowRecordEdgeMs = -1L;
    private static String windowBootId;

    /** This parked cycle's ACC-off edge (elapsedRealtime), 0 when not known. */
    private static long parkedOffEdgeMs(long nowMs) {
        long inProcess = inProcessOffEdgeMs();
        synchronized (WINDOW_LOCK) {
            if (inProcess > 0L) {
                if (inProcess != windowPersistedEdgeMs) {
                    windowPersistedEdgeMs = inProcess;
                    Byd100fPowerDownMarker record = windowRecord();
                    if (record != null) {
                        record.write(Byd100fPowerDownMarker.currentBootId(), inProcess);
                    }
                }
                return Byd100fParkedWindow.resolveOffEdge(inProcess, null, -1L, null, nowMs);
            }
            if (!windowRecordLoaded) {
                windowRecordLoaded = true;
                windowBootId = Byd100fPowerDownMarker.currentBootId();
                Byd100fPowerDownMarker record = windowRecord();
                if (record != null) {
                    windowRecordBootId = record.readBootId();
                    windowRecordEdgeMs = record.readValue();
                }
            }
            return Byd100fParkedWindow.resolveOffEdge(0L, windowRecordBootId,
                    windowRecordEdgeMs, windowBootId, nowMs);
        }
    }

    private static Byd100fPowerDownMarker windowRecord() {
        try {
            return new Byd100fPowerDownMarker(new java.io.File(
                    com.overdrive.app.util.ScratchRoot.path(Byd100fParkedWindow.FILE_NAME)),
                    Byd100fParkedWindow.HEADER);
        } catch (Throwable t) {
            return null;
        }
    }

    private static long inProcessOffEdgeMs() {
        try {
            return com.overdrive.app.daemon.CameraDaemon.admittedAccOffEdgeElapsedMs();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static Boolean admittedAccOffHint() {
        try {
            return com.overdrive.app.daemon.CameraDaemon.admittedAccOffHint();
        } catch (Throwable t) {
            return null;
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean RESTORE_CHECKED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Once per process, before the first camera open on BYD100F: a power-down recorded by an
     * earlier daemon in this boot holds the camera closed again while parked (#1911: a daemon
     * restart at 21:06 reopened the powered-down camera, and HAL event 8 followed on every open
     * until a reboot). A record from another boot, or found at ACC ON, is deleted.
     *
     * @return a line to log when the hold was restored, or null
     */
    static String restorePowerDownAfterRestart(Boolean accOffHint, long nowMs) {
        if (!RESTORE_CHECKED.compareAndSet(false, true)) return null;
        Byd100fPowerDownMarker marker = marker();
        if (marker == null) return null;
        boolean present = marker.exists();
        int decision = Byd100fPowerDownMarker.restoreDecision(
                present ? marker.readBootId() : null, present,
                Byd100fPowerDownMarker.currentBootId(), accOffHint);
        if (decision == Byd100fPowerDownMarker.RESTORE_CLEAR) {
            marker.clear();
            return null;
        }
        if (decision != Byd100fPowerDownMarker.RESTORE_HOLD) return null;
        // ACC ON baseline 0: any ACC ON report in this process means the parked cycle is over.
        if (!STAND_DOWN.enterPowerDown(ReverseViewCameraGate.freshGear(), 0L, unlockMs(),
                nowMs)) {
            return null;
        }
        return POWER_DOWN_LOG + " — restored after a daemon restart in the same parked cycle";
    }

    private static volatile Byd100fPowerDownMarker markerInstance;

    private static Byd100fPowerDownMarker marker() {
        Byd100fPowerDownMarker m = markerInstance;
        if (m != null) return m;
        try {
            m = new Byd100fPowerDownMarker(new java.io.File(
                    com.overdrive.app.util.ScratchRoot.path(Byd100fPowerDownMarker.FILE_NAME)));
        } catch (Throwable t) {
            return null;
        }
        markerInstance = m;
        return m;
    }

    private static void writeMarker() {
        Byd100fPowerDownMarker m = marker();
        if (m != null) m.write(Byd100fPowerDownMarker.currentBootId(), System.currentTimeMillis());
    }

    private static void clearMarker() {
        Byd100fPowerDownMarker m = marker();
        if (m != null && m.exists()) m.clear();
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
        // #1911: the car powered the cameras down while parked; only ACC ON (or a gear change,
        // which needs it) ends this one, never an unlock.
        private volatile boolean powerDown;
        private long sinceMs;
        private long accOnEdgeAtStart;
        private long unlockAtStart;
        private int lastGear;
        private String pendingReason;

        boolean active() {
            return active;
        }

        boolean powerDown() {
            return powerDown;
        }

        /**
         * Starts a power-down stand-down, or turns an active proven-dead one into it (its clocks
         * and baselines are kept).
         *
         * @return true when this call made it a power-down (false if it already was)
         */
        synchronized boolean enterPowerDown(int freshGear, long accOnEdgeMs, long unlockMs,
                long nowMs) {
            if (powerDown) return false;
            if (!active) enter(freshGear, accOnEdgeMs, unlockMs, nowMs);
            powerDown = true;
            return true;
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
                if (pendingReason == null && unlockReopens && !powerDown) {
                    pendingReason = "unlock";
                }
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
            powerDown = false;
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
