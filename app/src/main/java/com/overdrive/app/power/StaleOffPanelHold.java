package com.overdrive.app.power;

/**
 * Keeps the head-unit panel lit when sentry's power reading is stuck on OFF while the car is on (#1831).
 *
 * <p>After a head-unit restart while parked, a Seal (D50F) kept reading
 * {@code BYDAutoBodyworkDevice.getPowerLevel()} as OFF for minutes after the driver switched on, and
 * the bodywork listener never delivered the change. Sentry kept turning the backlight off every 10 s,
 * so the driver sat at a black screen until a long-press restart.
 *
 * <p>Two readings showed the car was on: the 12 V rail charging (13.4 V against 12.5–12.8 V parked)
 * and the MCU awake with no sentry wake behind it. Neither proves it alone. The car tops up the 12 V
 * battery while parked, and sentry's own periodic wake brings the MCU up for a while. So the hold
 * needs both, on consecutive heartbeats, after sentry has been armed for a while. A hold only keeps
 * the panel lit. It never leaves sentry, so a false positive costs a lit screen, never a disarmed car.
 */
public final class StaleOffPanelHold {

    /** A charging rail: the DC-DC converter is running. Parked rails read 12.5–12.8 V. */
    public static final double CHARGING_RAIL_VOLTS = 13.0;
    /** Right after switch-off the rail and MCU stay up for a while; ignore that window. */
    public static final long MIN_SENTRY_AGE_MS = 120_000L;
    /** The MCU reads awake for a while after sentry's own wake; only later counts as the car's doing. */
    public static final long OWN_WAKE_GRACE_MS = 90_000L;
    /** Consecutive heartbeats with the evidence before the panel is held on. */
    public static final int TICKS_TO_HOLD = 2;
    /** Consecutive heartbeats without it before the hold ends. */
    public static final int TICKS_TO_RELEASE = 2;

    private int evidenceTicks;
    private int quietTicks;
    private boolean holding;

    /** True when this heartbeat's readings say the car is on despite a sentry OFF. */
    public static boolean evidence(long sentryAgeMs, Double railVolts, Integer mcuStatus,
                                   long sinceOwnWakeMs) {
        return sentryAgeMs >= MIN_SENTRY_AGE_MS
                && railVolts != null && railVolts >= CHARGING_RAIL_VOLTS
                && mcuStatus != null && mcuStatus == 1
                && sinceOwnWakeMs >= OWN_WAKE_GRACE_MS;
    }

    /**
     * Feeds one heartbeat and returns whether the panel should be held on. Out of sentry the hold
     * always ends. A missing reading counts as no evidence.
     */
    public synchronized boolean observe(boolean sentryMode, long sentryAgeMs, Double railVolts,
                                        Integer mcuStatus, long sinceOwnWakeMs) {
        if (!sentryMode) {
            reset();
            return false;
        }
        if (evidence(sentryAgeMs, railVolts, mcuStatus, sinceOwnWakeMs)) {
            quietTicks = 0;
            if (++evidenceTicks >= TICKS_TO_HOLD) holding = true;
        } else {
            evidenceTicks = 0;
            if (holding && ++quietTicks >= TICKS_TO_RELEASE) {
                holding = false;
                quietTicks = 0;
            }
        }
        return holding;
    }

    public synchronized boolean isHolding() {
        return holding;
    }

    public synchronized void reset() {
        evidenceTicks = 0;
        quietTicks = 0;
        holding = false;
    }
}
