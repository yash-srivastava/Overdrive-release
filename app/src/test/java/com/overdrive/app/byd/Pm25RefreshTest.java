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
        assertEquals(0, Pm25Refresh.slot(0));
        assertEquals(37, Pm25Refresh.slot(37));
    }
}
