package com.overdrive.app.telemetry;

/**
 * DI5 burn-in overlay only (#1869): what to draw, grey, while the speed or gear source has a short gap.
 *
 * <p>On DI5 the gear's freshness follows the dynamics feed, and that feed can stall for 5 to 13 s while
 * the car drives on, so a third of a drive was burned in as an unknown gear and the DIRECT path blanked
 * speed 3 s into a gap. The renderer keeps the last value it drew as known and, inside a short window,
 * draws it grey as "not current" instead of a blank; past the window it is unknown, as before
 * (#1017/#1608: unknown rather than stale).
 *
 * <p>This is display state of the renderer alone. The collector's snapshot, GearMonitor, the trip file
 * and every safety gate keep the real fresh reading: a held value never leaves the overlay.
 *
 * <p>Gear: only a driving gear (D, M, S) is held, for at most {@link #GEAR_HOLD_MS} after its source
 * observed it, and only while the car is seen moving now: by a current speed reading, else by a live
 * GPS fix. P, N and R are never held (a held P or N would be wrong as soon as the car moves, and R is
 * short manoeuvres around a stop), a gear change is never invented, and a stop (a current 0 km/h) or
 * no motion evidence ends the hold.
 *
 * <p>Speed: the last known value is held for at most {@link #SPEED_HOLD_MS} after its source observed
 * it, the window the dump path already draws grey in, so the 3 s DIRECT cutoff no longer blanks a
 * value that is a few seconds old. A value the collector quarantined as frozen is never held.
 */
final class DiLink5OverlayHold {

    /** A held driving gear stays drawn this long after its source observed it. */
    static final long GEAR_HOLD_MS = 15_000L;
    /** The overlay's existing unknown-after window for a DI5 value (dump path). */
    static final long SPEED_HOLD_MS = 12_000L;
    /** A speed reading this young counts as current for motion. */
    static final long SPEED_CURRENT_MS = 4_000L;
    /** GPS Doppler at or above this reads as moving (a fix without Doppler reports 0). */
    static final double GPS_MOVING_KMH = 5.0;

    private int gear = 0;
    private long gearAtMs = -1L;
    private int speedKmh = 0;
    private long speedAtMs = -1L;

    /** A gear the overlay draws as known, with when its source observed it. */
    void gearKnown(int gearMode, long observedAtMs) {
        gear = gearMode;
        gearAtMs = observedAtMs;
    }

    /** A speed the overlay draws as known, with when its source observed it. */
    void speedKnown(int kmh, long observedAtMs) {
        speedKmh = kmh;
        speedAtMs = observedAtMs;
    }

    /** The gear to draw grey for an unknown reading now, or 0 for none ("-"). */
    int heldGear(long nowMs, boolean moving) {
        if (gearAtMs <= 0L || !isDrivingGear(gear) || !moving) return 0;
        long age = nowMs - gearAtMs;
        return age >= 0L && age <= GEAR_HOLD_MS ? gear : 0;
    }

    /** The speed to draw grey for an unknown reading now, or -1 for none ("--"). */
    int heldSpeed(long nowMs, boolean quarantined) {
        if (quarantined) {
            speedAtMs = -1L;
            return -1;
        }
        if (speedAtMs <= 0L) return -1;
        long age = nowMs - speedAtMs;
        return age >= 0L && age <= SPEED_HOLD_MS ? speedKmh : -1;
    }

    static boolean isDrivingGear(int gearMode) {
        return gearMode == com.overdrive.app.monitor.GearMonitor.GEAR_D
                || gearMode == com.overdrive.app.monitor.GearMonitor.GEAR_M
                || gearMode == com.overdrive.app.monitor.GearMonitor.GEAR_S;
    }

    /**
     * Whether the car is seen moving now. A current speed reading decides (a 0 is a stop, whatever GPS
     * says); without one, a live GPS fix's Doppler must show motion. No evidence is not motion.
     */
    static boolean isMoving(boolean speedCurrent, int speedKmh, boolean gpsLive, double gpsKmh) {
        if (speedCurrent) return speedKmh > 0;
        return gpsLive && gpsKmh >= GPS_MOVING_KMH;
    }
}
