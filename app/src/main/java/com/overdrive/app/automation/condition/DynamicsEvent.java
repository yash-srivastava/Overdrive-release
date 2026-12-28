package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.logging.DaemonLogger;

/**
 * Publishes the fast dynamic-driving inputs — speed, accelerator, brake and steering angle —
 * into the automation state at a FAST cadence so an "accelerator past X%" / "hard brake"
 * / "steering past Y°" automation fires promptly. The same speed reading also feeds the hard
 * braking / hard acceleration episodes ({@link HardMotionDetector}).
 *
 * <p><b>Why a dedicated fast poll.</b> These inputs piggy-backed on the telemetry
 * snapshot ({@link BydEvent#bydEvent}), which is built sub-second WHILE DRIVING but only
 * every ~5s while STATIONARY (the RoadSense fast-dynamics poll refreshes its own atomic
 * but never calls {@code build()}). So a pedal/steering trigger lagged the driver by up
 * to ~5s — the reported "trigger delay". This poll reads the same live SDK getters
 * directly on the daemon at a fast cadence and publishes on value transitions, exactly
 * like {@link TurnSignalEvent} does for the indicators.
 *
 * <p><b>Zero cost unless such an automation exists.</b> The shared task exists only while at
 * least one input is referenced, and each getter remains independently gated inside the task.
 */
public final class DynamicsEvent {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");
    static final long POLL_MS = 250L;
    /**
     * Wanted by a Home tile alone, once a second (a tile shows no more), unless it shows hard braking or acceleration,
     * whose episodes need the fast speed samples.
     */
    static final long HOME_POLL_MS = 1_000L;
    private static final ConditionalPoller poller = new ConditionalPoller(
            "dynamics",
            POLL_MS,
            DynamicsEvent::referenced,
            DynamicsEvent::poll,
            true,
            () -> com.overdrive.app.automation.HomeSignals.shown(BydEvent.HARD_BRAKE)
                    || com.overdrive.app.automation.HomeSignals.shown(BydEvent.HARD_ACCEL) ? POLL_MS : HOME_POLL_MS);

    // Hard braking / acceleration episodes from the speed. The poll's own worker thread only.
    private static final HardMotionDetector hardMotion = new HardMotionDetector();

    private DynamicsEvent() {}

    private static boolean referenced() {
        return Automations.isEventReferenced(BydEvent.SPEED_KMPH)
                || Automations.isEventReferenced(BydEvent.SPEED_MPH)
                || Automations.isEventReferenced(BydEvent.ACCELERATOR)
                || Automations.isEventReferenced(BydEvent.BRAKE)
                || Automations.isEventReferenced(BydEvent.STEERING_ANGLE)
                || hardMotionReferenced();
    }

    private static boolean hardMotionReferenced() {
        return Automations.isEventReferenced(BydEvent.HARD_BRAKE)
                || Automations.isEventReferenced(BydEvent.HARD_ACCEL);
    }

    public static void refresh() {
        poller.refresh();
    }

    static boolean isScheduledForTest() {
        return poller.isScheduledForTest();
    }

    /** The pace it runs at now, ms; 0 while it doesn't run. */
    static long periodForTest() {
        return poller.scheduledPeriodForTest();
    }

    /**
     * Read all four dynamic inputs NOW and publish them, ignoring the per-signal reference gate.
     * For the editor's live-value hints only: these keys are {@code FAST_POLL_OWNED}, so the
     * snapshot path drops them and this poll is their only publisher — but the poll is gated on a
     * rule already referencing them, so in the editor they had no publisher at all and read "not
     * reported yet on this car". Store-only while nothing is enabled, so it cannot fire a rule.
     */
    public static void seedForEditor() {
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            double speed = collector.readSpeedNowKmh();
            BydEvent.publishSpeedKmh(speed);
            int a = collector.readAccelNow();
            if (a != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.ACCELERATOR, a);
            int b = collector.readBrakeNow();
            if (b != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.BRAKE, b);
            int s = collector.readSteeringNow();
            if (s != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.STEERING_ANGLE, s);
            // No episode to show: hard braking and acceleration read their resting 0.
            BydEvent.publishHardMotion(null, System.nanoTime() / 1_000_000L);
        } catch (Throwable t) {
            logger.warn("Failed to seed dynamics for the editor: " + t.getMessage());
        }
    }

    private static void poll() {
        BydDataCollector collector = BydDataCollector.getInstance();
        if (Automations.isEventReferenced(BydEvent.SPEED_KMPH)
                || Automations.isEventReferenced(BydEvent.SPEED_MPH)) {
            BydEvent.pollSpeed();
        }
        if (Automations.isEventReferenced(BydEvent.ACCELERATOR)) {
            int a = collector.readAccelNow();
            if (a != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.ACCELERATOR, a);
        }
        if (Automations.isEventReferenced(BydEvent.BRAKE)) {
            int b = collector.readBrakeNow();
            if (b != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.BRAKE, b);
        }
        if (Automations.isEventReferenced(BydEvent.STEERING_ANGLE)) {
            int s = collector.readSteeringNow();
            if (s != BydVehicleData.UNAVAILABLE) Automations.update(BydEvent.STEERING_ANGLE, s);
        }
        if (hardMotionReferenced()) {
            BydEvent.pollHardMotion(hardMotion, System.nanoTime() / 1_000_000L);
        }
    }
}
