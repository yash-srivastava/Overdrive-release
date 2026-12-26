package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class Pm25RefreshTest {
    @Test
    public void readsEveryPollWhileARuleNeedsIt() {
        assertTrue(Pm25Refresh.due(true, 1_000L, 999L));
        assertTrue(Pm25Refresh.due(true, 1_000L, 1_000L));
    }

    @Test
    public void readsTheFirstPollWithoutARule() {
        assertTrue(Pm25Refresh.due(false, 5_000L, 0L));
    }

    @Test
    public void withoutARuleReadsAgainOnlyAfterTheDisplayPeriod() {
        long last = 100_000L;
        assertFalse(Pm25Refresh.due(false, last + 5_000L, last));
        assertFalse(Pm25Refresh.due(false, last + Pm25Refresh.DISPLAY_MS - 1, last));
        assertTrue(Pm25Refresh.due(false, last + Pm25Refresh.DISPLAY_MS, last));
        assertTrue(Pm25Refresh.due(false, last + 90_000L, last)); // a parked poll every 90 s reads each time
    }

    @Test
    public void aClockThatWentBackwardsReadsAgain() {
        assertTrue(Pm25Refresh.due(false, 50_000L, 100_000L));
    }

    @Test
    public void aSentinelClearsTheSlotAndZeroIsAReading() {
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(-1));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(Integer.MIN_VALUE));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(-2147482648)); // PM2P5_COMMAND_FAILED
        assertEquals(0, Pm25Refresh.slot(0));
        assertEquals(37, Pm25Refresh.slot(37));
    }

    @Test
    public void onlyBydsRangeIsAReading() {
        assertEquals(3000, Pm25Refresh.slot(Pm25Refresh.VALUE_MAX));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(Pm25Refresh.VALUE_MAX + 1));
        // DiLink 3/4's answer for a signal the car doesn't have (DEVICE_THE_FEATURE_LINK_ERROR)
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(65535));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(0x7FFF));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.slot(Integer.MAX_VALUE));
    }

    @Test
    public void aCabinOnlyCarHasNoOutsideReading() {
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.outside(0, true));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.outside(42, true));
        assertEquals(42, Pm25Refresh.outside(42, false));
        assertEquals(0, Pm25Refresh.outside(0, false));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.outside(65535, false));
    }

    @Test
    public void theCloudsCabinValueGetsTheSameRangeAndItsZeroNeedsTheCarOnline() {
        assertEquals(25, Pm25Refresh.cloudInside(25, false));
        assertEquals(0, Pm25Refresh.cloudInside(0, true));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.cloudInside(0, false));
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.cloudInside(-1, true)); // absent key
        assertEquals(BydVehicleData.UNAVAILABLE, Pm25Refresh.cloudInside(65535, true));
    }

    @Test
    public void theDualChannelConfigIsAskedOnceUnlessTheCarDidNotAnswer() {
        long t = 1_000_000L;
        assertTrue(Pm25Refresh.probeChannel(true, false, t, 0L)); // first read of an init
        assertFalse(Pm25Refresh.probeChannel(false, true, t + 3_600_000L, t)); // a definite answer stands
        assertFalse(Pm25Refresh.probeChannel(false, false, t + Pm25Refresh.CHANNEL_REPROBE_MS - 1, t));
        assertTrue(Pm25Refresh.probeChannel(false, false, t + Pm25Refresh.CHANNEL_REPROBE_MS, t));
        assertTrue(Pm25Refresh.probeChannel(false, false, t - 1L, t)); // a clock that went back
    }
}
