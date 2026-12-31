package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The voltage curves are from drivers' cars; "h" is hours after the first reading of the park. */
public class Low12vGuardTest {
    private static final long MIN = 60_000L;
    private static final int OFF = 0;
    private static final int ON = 2;

    private final Low12vGuard guard = new Low12vGuard();
    private long now = 1_000_000L;
    private final long start = now;
    private Integer dc = OFF;
    private String stopped;
    private double stoppedAt = -1;

    /** One reading a minute at {@code volts} until {@code h}. */
    private Low12vGuardTest hold(double volts, double h) {
        while (now < start + Math.round(h * 60) * MIN) {
            now += MIN;
            String why = guard.observe(now, volts, dc);
            if (why != null && stopped == null) {
                stopped = why;
                stoppedAt = (now - start) / 3_600_000.0;
            }
        }
        return this;
    }

    private Low12vGuardTest charge(double volts, double h) {
        Integer before = dc;
        dc = before == null ? null : ON;
        hold(volts, h);
        dc = before;
        return this;
    }

    // ── The car that died (#2807): a lithium battery the car stopped charging ──

    @Test
    public void lithiumBatteryStopsHoursBeforeItIsEmpty() {
        charge(13.9, 0.5).hold(13.3, 6.5).hold(13.2, 10.8).hold(13.1, 17.6).hold(12.7, 21.3);
        assertNotNull("the head unit went dark at 21.3 h", stopped);
        assertEquals("20 minutes after it fell to 12.7 V", 17.95, stoppedAt, 0.05);
        assertTrue(stopped, stopped.contains("12.7") && stopped.contains("lithium"));
    }

    /** The same car on days that ended well: up to 20 hours without a charge, 8 of them at one value. */
    @Test
    public void healthyLithiumDaysNeverStop() {
        charge(13.9, 0.3).hold(13.3, 5.6).hold(13.2, 13.6).hold(12.9, 14.6);
        charge(13.9, 17.6).hold(13.3, 24.9);
        charge(13.7, 26.0).hold(13.3, 30.6).hold(13.2, 36.9).hold(13.1, 44.2);
        charge(13.8, 46.0);
        assertNull(stopped);
        assertTrue(guard.isLithium());
    }

    @Test
    public void aFlickeringLithiumReadingStillCounts() {
        charge(13.9, 0.5).hold(13.2, 3);
        for (double h = 3; h < 5; h += 0.4) hold(13.1, h + 0.2).hold(13.2, h + 0.4);
        assertTrue(guard.isLithium());
    }

    /** Not every car says that it charges, but the voltage does. */
    @Test
    public void aHighReadingCountsAsACharge() {
        hold(13.9, 0.5).hold(13.3, 6.5).hold(13.2, 9);
        assertTrue(guard.isLithium());
        hold(13.6, 9.2).hold(12.7, 15.4);
        assertNull(stopped);
        hold(12.7, 16);
        assertEquals("6 hours and 20 minutes after that charge", 15.53, stoppedAt, 0.05);
    }

    /** A lithium battery drops to 12.6 V for a minute or two whenever the car wakes. */
    @Test
    public void shortDipsDoNotCount() {
        charge(13.9, 0.5).hold(13.3, 5).hold(13.2, 9);
        assertTrue(guard.isLithium());
        for (double h = 9; h < 20; h += 0.5) hold(12.6, h + 0.3).hold(13.2, h + 0.5);
        assertNull(stopped);
    }

    /** While the car tops its battery up every few hours, 12.7 V is only a low reading, never an empty battery. */
    @Test
    public void lithiumNeverStopsWhileTheCarStillCharges() {
        charge(13.9, 0.5).hold(13.3, 3).hold(13.2, 4);
        assertTrue(guard.isLithium());
        hold(12.7, 6.4);
        charge(13.9, 7).hold(12.7, 12.9);
        charge(13.9, 13.5);
        assertNull(stopped);
    }

    // ── Lead batteries: 12.7 V is full ──

    @Test
    public void healthyLeadBatteryNeverStops() {
        for (double h = 0; h < 40; h += 6) {
            charge(13.6, h + 0.8).hold(13.3, h + 0.83).hold(13.1, h + 1.0).hold(12.8, h + 2).hold(12.7, h + 4.9)
                    .hold(12.6, h + 6);
        }
        assertNull(stopped);
        assertFalse(guard.isLithium());
    }

    /** Frozen for hours because the car's network sleeps: the same in a healthy car and in one that is dying. */
    @Test
    public void aReadingThatStandsStillIsNoReason() {
        charge(13.8, 0.5).hold(13.0, 7);
        charge(13.8, 8).hold(12.4, 20);
        assertNull(stopped);
    }

    /** Its network fell asleep right after a charge: 13.2 V is what the charge left behind, not a lithium battery. */
    @Test
    public void surfaceChargeIsNotLithium() {
        charge(13.6, 0.8).hold(13.2, 4).hold(12.7, 16);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    /** The car woke hours later and its reading came down from the charge step by step. */
    @Test
    public void aReadingOnItsWayDownIsNotLithium() {
        charge(13.6, 0.8).hold(13.3, 4).hold(13.2, 4.1).hold(13.1, 4.3).hold(12.9, 4.4).hold(12.7, 16);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    @Test
    public void aChargeInBetweenStartsTheCheckOver() {
        charge(13.6, 0.8).hold(13.3, 3).hold(13.2, 3.1);
        charge(13.9, 3.6).hold(13.2, 3.7).hold(12.7, 16);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    @Test
    public void aFullLeadBatteryIsNotLithium() {
        charge(13.6, 0.8).hold(13.0, 4).hold(12.9, 8).hold(12.7, 20);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    /** Charging a tired lead battery starts at a voltage where a lithium one would rest. */
    @Test
    public void aSlowChargeIsNotLithium() {
        charge(13.6, 0.8).charge(13.3, 4).charge(13.2, 8);
        assertFalse(guard.isLithium());
        hold(12.7, 20);
        assertNull(stopped);
    }

    @Test
    public void aRisingReadingIsNotLithium() {
        // Hours after the charge the car woke for a moment and charged unseen.
        charge(13.6, 0.8).hold(13.1, 4).hold(13.2, 5).hold(12.7, 16);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    @Test
    public void withoutTheChargingStateNothingIsCalledLithium() {
        dc = null;
        charge(13.9, 0.5).hold(13.3, 6.5).hold(13.2, 10.8).hold(13.1, 17.6).hold(12.7, 30);
        assertFalse(guard.isLithium());
        assertNull(stopped);
    }

    // ── Empty, whatever it is made of ──

    @Test
    public void anyBatteryStopsAtTheWarningLine() {
        dc = null;
        charge(13.6, 0.5).hold(12.7, 3).hold(12.2, 5).hold(11.8, 7);
        assertNull("low, but this car charged again from there", stopped);
        hold(11.5, 8);
        assertEquals(7.35, stoppedAt, 0.05);
        assertTrue(stopped, stopped.contains("11.5"));
    }

    @Test
    public void aCarThatChargesAgainCarriesOn() {
        charge(13.6, 0.5).hold(12.4, 3).hold(11.4, 3.3);
        charge(13.9, 4).hold(12.7, 8);
        assertNull(stopped);
    }

    @Test
    public void aReadingThatWasNeverPlausibleIsIgnored() {
        hold(10.8, 12);
        assertNull(stopped);
    }

    // ── Readings that are missing ──

    /** The head unit slept: the car may have charged meanwhile, so every clock starts over. */
    @Test
    public void aGapStartsOver() {
        charge(13.9, 0.5).hold(13.3, 1.5);
        now += 3 * 60 * MIN;
        hold(13.2, 6).hold(12.7, 11.4);
        assertFalse("13.3 V before the gap proves nothing after it", guard.isLithium());
        assertNull(stopped);
    }

    @Test
    public void theHoldDoesNotBridgeAGap() {
        charge(13.6, 0.5).hold(12.4, 2).hold(11.4, 2.2);
        now += 30 * MIN;
        hold(11.4, 3.0);
        assertNull(stopped);
        hold(11.4, 3.2);
        assertNotNull(stopped);
    }

    @Test
    public void readingsThatAreNoVoltageAreSkipped() {
        charge(13.6, 0.5).hold(12.4, 1);
        double h = 1;
        for (double odd : new double[] {0, -1, 65535, Double.NaN, Double.POSITIVE_INFINITY, 5.4}) {
            h += 1;
            hold(odd, h);
        }
        assertNull(stopped);
    }

    @Test
    public void itSaysSoOnce() {
        charge(13.6, 0.5).hold(12.4, 1).hold(11.2, 1.4);
        assertNotNull(stopped);
        now += MIN;
        assertNull(guard.observe(now, 11.2, dc));
        assertTrue(guard.isTripped());
    }
}
