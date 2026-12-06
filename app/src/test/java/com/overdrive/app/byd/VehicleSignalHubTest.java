package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public class VehicleSignalHubTest {

    @Test
    public void servesOnlyFreshSamplesInTheSameUnit() {
        AtomicLong now = new AtomicLong(1_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.SPEED_KMH, 72.5, 1.0, 900L);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 950L);

        assertEquals(72.5, hub.fresh(VehicleSignalHub.SPEED_KMH, 1.0, 100L), 0.0);
        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L), 0.0);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.SPEED_KMH, 1.60934, 150L)));
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 49L)));

        now.set(1_001L);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L)));
    }

    @Test
    public void olderSamplesCannotReplaceNewerObservations() {
        AtomicLong now = new AtomicLong(2_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 1_990L);
        hub.offer(VehicleSignalHub.GEAR, 2.0, 1.0, 1_980L);

        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 20L), 0.0);
    }

    @Test
    public void invalidSamplesAreNotPublished() {
        AtomicLong now = new AtomicLong(3_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, Double.NaN, 1.0, 3_000L);
        hub.offer(VehicleSignalHub.GEAR, Double.POSITIVE_INFINITY, 1.0, 3_000L);

        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 0L)));
    }
    // ── On-change trust: a sample stands for the car's until the hold, then one read confirms it ─────────────────

    private static final int SPEED = VehicleSignalHub.SPEED_KMH;
    private static final int BRAKE = VehicleSignalHub.BRAKE_PERCENT;
    private static final long HOLD = VehicleSignalHub.PUSH_HOLD_MS;

    /** A poller at [periodMs] for [ms] that reads [value] live on a miss; returns its live reads. */
    private static int poll(VehicleSignalHub hub, AtomicLong now, int signal, long periodMs, long ms,
                            java.util.function.LongToDoubleFunction value) {
        int reads = 0;
        long end = now.get() + ms;
        for (; now.get() < end; now.addAndGet(periodMs)) {
            if (Double.isNaN(hub.fresh(signal, 1.0, 0L))) {
                reads++;
                hub.offer(signal, value.applyAsDouble(now.get()), 1.0, now.get());
            }
        }
        return reads;
    }

    @Test
    public void aParkedCarsConstantSpeedIsReadOnceASecondWithoutAnyPush() {
        AtomicLong now = new AtomicLong(10_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        assertTrue("the speed is trusted from the start", hub.pushFed(SPEED));
        int reads = poll(hub, now, SPEED, 100L, 60_000L, t -> 0.0);
        // A 10 Hz poller read 600 times a minute; now one read past each hold (1.1 s at 10 Hz) confirms the value.
        assertTrue("reads " + reads, reads >= 50 && reads <= 61);
        assertTrue(hub.pushFed(SPEED));
    }

    @Test
    public void aChangeNoPushReportedIsCaughtByTheNextConfirmingReadAndTheSignalIsPolledAfter() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        poll(hub, now, SPEED, 100L, 5_000L, t -> 0.0);
        // The car starts moving and nothing is pushed: at most one hold late, then every 100 ms as before.
        long moved = now.get();
        int reads = poll(hub, now, SPEED, 100L, 10_000L, t -> (t - moved) / 1000.0);
        assertFalse(hub.pushFed(SPEED));
        assertTrue("reads " + reads, reads >= 85);
        hub.push(SPEED, 30.0, 1.0);
        assertTrue("its next push trusts it again", hub.pushFed(SPEED));
    }

    @Test
    public void aSignalWhoseShortChangesMatterWaitsForItsDeviceToDeliver() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        assertFalse(hub.pushFed(BRAKE));
        assertEquals("polled at its own rate until the speed device delivers", 600,
                poll(hub, now, BRAKE, 100L, 60_000L, t -> 0.0));
        hub.deviceEvent(VehicleSignalHub.SPEED_DEVICE, 12345);
        assertTrue(hub.pushFed(BRAKE));
        int reads = poll(hub, now, BRAKE, 100L, 60_000L, t -> 0.0);
        assertTrue("reads " + reads, reads >= 50 && reads <= 61);
        // The light device's events say nothing about the speed device.
        VehicleSignalHub other = new VehicleSignalHub(now::get);
        other.deviceEvent(VehicleSignalHub.LIGHT_DEVICE, 1);
        assertFalse(other.pushFed(BRAKE));
        assertTrue(other.pushFed(VehicleSignalHub.STOP_LAMP));
    }

    @Test
    public void thePowerAndTheGearAreNeverHeldBeyondThePollersAge() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.deviceEvent(VehicleSignalHub.SPEED_DEVICE, 1);
        assertFalse(hub.pushFed(VehicleSignalHub.GEAR));
        assertFalse(hub.pushFed(VehicleSignalHub.ENGINE_POWER_KW));
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 0L);
        now.set(51L);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L)));
    }

    @Test
    public void aPushStandsForTheCarUntilTheHoldWhateverThePollersOwnAge() {
        AtomicLong now = new AtomicLong(10_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(BRAKE, 0.0, 1.0);
        assertTrue(hub.pushFed(BRAKE));
        now.set(10_000L + HOLD);
        assertEquals(0.0, hub.fresh(BRAKE, 1.0, 100L), 0.0);
        now.set(10_000L + HOLD + 1);
        assertTrue("past the hold the poller reads", Double.isNaN(hub.fresh(BRAKE, 1.0, 100L)));
    }

    @Test
    public void aConfirmingReadPastTheHoldKeepsTheTrust() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(BRAKE, 0.0, 1.0);
        hub.offer(BRAKE, 0.0, 1.0, HOLD + 100L);
        assertTrue(hub.pushFed(BRAKE));
        now.set(2 * HOLD);
        assertEquals("the read restarts the hold", 0.0, hub.fresh(BRAKE, 1.0, 0L), 0.0);
    }

    @Test
    public void aDisagreeingReadWithinTheHoldIsNoEvidence() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 50.0, 1.0);
        // Another reader's live read while the car accelerates; its push may still be queued.
        hub.offer(SPEED, 50.6, 1.0, 300L);
        assertTrue(hub.pushFed(SPEED));
        now.set(500L);
        assertEquals(50.6, hub.fresh(SPEED, 1.0, 0L), 0.0);
    }

    @Test
    public void aPushIsStampedWhenItWasQueuedAndALateQueueIsNotTrusted() {
        AtomicLong now = new AtomicLong(10_000L);
        AtomicLong delay = new AtomicLong(VehicleSignalHub.MAX_PUSH_DELAY_MS + 150L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get, delay::get);
        hub.push(SPEED, 30.0, 1.0);
        assertFalse("pushes from a late queue are old", hub.pushFed(SPEED));
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 100L)));
        // A live read is newer than the late push and is kept over it.
        hub.offer(SPEED, 31.0, 1.0, 9_990L);
        assertEquals(31.0, hub.fresh(SPEED, 1.0, 100L), 0.0);

        delay.set(80L);
        now.set(10_100L);
        hub.push(SPEED, 32.0, 1.0);
        assertTrue(hub.pushFed(SPEED));
        now.set(10_100L + HOLD - 80L);
        assertEquals(32.0, hub.fresh(SPEED, 1.0, 0L), 0.0);
        now.set(10_100L + HOLD - 79L);
        assertTrue("its age counts from when it was queued", Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
    }

    @Test
    public void droppedSdkEventsMakeEverySampleBeReadAgainAndTheDevicesDeliverAgain() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(SPEED, 0.0, 1.0, 0L);
        hub.deviceEvent(VehicleSignalHub.LIGHT_DEVICE, 7);
        hub.push(VehicleSignalHub.TURN_FLASH, 2.0, 1.0);
        hub.forgetPushes();
        now.set(10L);
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
        assertTrue(hub.pushFed(SPEED));
        assertFalse(hub.pushFed(VehicleSignalHub.TURN_FLASH));
        assertFalse(hub.pushFed(VehicleSignalHub.STOP_LAMP));
    }

    @Test
    public void aPushInAnotherUnitIsNeverServed() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 80.0, 1.60934);
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
        assertEquals(80.0, hub.fresh(SPEED, 1.60934, 0L), 0.0);
    }

    @Test
    public void theSummaryComesEveryMinuteWithZerosSoACarThatPushesNothingSaysSo() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        assertNull("the first call opens the window", hub.summaryIfDue());
        poll(hub, now, SPEED, 100L, 30_000L, t -> 0.0);
        poll(hub, now, BRAKE, 100L, 30_000L, t -> 0.0);
        String line = hub.summaryIfDue();
        assertTrue(line, line.startsWith("Vehicle signals, 60 s: speed device 0 events, light device 0 events;"));
        java.util.regex.Matcher speed = java.util.regex.Pattern.compile("speed 0/(\\d+)/(\\d+)[,;]?").matcher(line);
        assertTrue(line, speed.find());
        int read = Integer.parseInt(speed.group(1));
        assertTrue(line, read >= 25 && read <= 31);
        assertEquals(line, 300, read + Integer.parseInt(speed.group(2)));
        assertTrue(line, line.contains("brake 0/300/0 (polled)"));
        assertNull("not again before a minute", hub.summaryIfDue());

        hub.deviceEvent(VehicleSignalHub.LIGHT_DEVICE, 26976);
        hub.deviceEvent(VehicleSignalHub.LIGHT_DEVICE, 26976);
        hub.push(VehicleSignalHub.TURN_FLASH, 2.0, 1.0);
        now.addAndGet(VehicleSignalHub.SUMMARY_MS);
        line = hub.summaryIfDue();
        assertTrue(line, line.contains("light device 2 events (ids 26976x2)"));
        assertTrue(line, line.contains("turn 1/0/0"));

        now.addAndGet(VehicleSignalHub.SUMMARY_MS);
        assertNull("a minute with nothing at all logs nothing", hub.summaryIfDue());
    }
}
