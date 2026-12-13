package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pins the per-corner pressure alarm rules that used to live inline in BydDataCollector. */
public class TyreAlarmLatchTest {
    private static final int LOW = 234;
    private static final int HIGH = 310;
    private static final int CRITICAL = 152;
    private static final int NORMAL = BydVehicleData.TYRE_PRESSURE_STATE_NORMAL;
    private static final int OVER = BydVehicleData.TYRE_PRESSURE_STATE_OVERPRESSURE;
    private static final int UNDER = BydVehicleData.TYRE_PRESSURE_STATE_UNDERPRESSURE;

    private static TyreAlarmLatch.Result read(TyreAlarmLatch latch, int wheel, int kPa, int state) {
        return latch.evaluate(wheel, kPa, state, LOW, HIGH, CRITICAL);
    }

    /** Feeds kPa readings with a normal enum to one wheel and returns how many notifications fired. */
    private static int fires(TyreAlarmLatch latch, int wheel, int... readings) {
        int fired = 0;
        for (int kPa : readings) {
            TyreAlarmLatch.Result r = read(latch, wheel, kPa, NORMAL);
            if (r != null && r.fireLevel > 0) fired++;
        }
        return fired;
    }

    @Test
    public void lowTyreNeedsTwoReadsThenFiresOnceAndStaysSilent() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 0, 230, NORMAL));
        TyreAlarmLatch.Result fired = read(latch, 0, 230, NORMAL);
        assertEquals(1, fired.fireLevel);
        assertFalse(fired.over);
        assertEquals(0, fires(latch, 0, 230, 229, 231, 230));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void firmwareAlarmFiresOnTheFirstReadAndKpaDecidesTheDirection() {
        assertEquals(1, read(new TyreAlarmLatch(), 0, 250, UNDER).fireLevel);
        assertTrue(read(new TyreAlarmLatch(), 1, BydVehicleData.UNAVAILABLE, OVER).over);
        assertFalse(read(new TyreAlarmLatch(), 0, 230, OVER).over);
    }

    @Test
    public void rearmsAfterTwoNormalReadsAndFiresAgainOnTheNextDrop() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertNull(read(latch, 0, 240, NORMAL));
        assertTrue(read(latch, 0, 240, NORMAL).rearmed);
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 228, 228));
    }

    @Test
    public void aReadingAtTheLimitCountsAsNormalForRearm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, LOW, LOW));
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 230, 230));
    }

    @Test
    public void anAbnormalReadRestartsTheRearmCount() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, 240, 230, 240));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void criticalEscalatesAfterTwoDeflatedReadsOnceOnly() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertNull(read(latch, 0, 150, NORMAL));
        assertEquals(2, read(latch, 0, 150, NORMAL).fireLevel);
        assertEquals(0, fires(latch, 0, 150, 150, 140, 230));
    }

    @Test
    public void aLoneDeflationSpikeDoesNotFireCriticalEvenWithAFirmwareAlarm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, 150, 230, 150, 230));
        assertEquals(1, latch.latchedLevel(0));
        TyreAlarmLatch firmware = new TyreAlarmLatch();
        assertEquals(1, read(firmware, 0, 150, UNDER).fireLevel);
        assertEquals(2, read(firmware, 0, 150, UNDER).fireLevel);
    }

    @Test
    public void overpressureFiresOnceAndRearmsBelowTheCeiling() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 1, 315, NORMAL));
        assertTrue(read(latch, 1, 315, NORMAL).over);
        assertEquals(0, fires(latch, 1, 316, 315, HIGH, HIGH));
        assertEquals(0, latch.latchedLevel(1));
    }

    @Test
    public void invalidReadingsAdvanceNothingAndNeverRearm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 0, 230, NORMAL));
        assertNull(read(latch, 0, -1, -1));
        assertNull(read(latch, 0, BydVehicleData.UNAVAILABLE, -1));
        assertEquals(1, read(latch, 0, 230, NORMAL).fireLevel);
        for (int n = 0; n < 10; n++) assertNull(read(latch, 0, -1, -1));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void aShortKpaDropoutWithAnEnumAtZeroDoesNotRearmButADeadChannelDoes() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNotNull(read(latch, 0, 250, UNDER)); // proves the enum channel is live
        for (int n = 0; n < TyreAlarmLatch.KPA_DEAD_STREAK - 1; n++) assertNull(read(latch, 0, -1, NORMAL));
        assertEquals(1, latch.latchedLevel(0));
        assertNull(read(latch, 0, -1, NORMAL));
        assertTrue(read(latch, 0, -1, NORMAL).rearmed);
    }

    @Test
    public void anEnumThatNeverReportedAnAlarmCannotRearmWithoutKpa() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        for (int n = 0; n < 12; n++) assertNull(read(latch, 0, -1, NORMAL));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void rollbackLetsTheNextReadFireAgain() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        latch.rollback(0);
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 230));
    }

    @Test
    public void cornersAreIndependent() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, latch.latchedLevel(1));
        assertEquals(1, fires(latch, 3, 230, 230));
    }
}
