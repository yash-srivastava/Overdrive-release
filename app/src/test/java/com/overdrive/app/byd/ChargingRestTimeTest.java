package com.overdrive.app.byd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChargingRestTimeTest {
    @Test
    public void aChargeThatTakesDaysIsKept() {
        assertTrue(BydDataCollector.isChargingRestTime(0, 40));
        assertTrue(BydDataCollector.isChargingRestTime(23, 59));
        assertTrue(BydDataCollector.isChargingRestTime(61, 38));
        assertTrue(BydDataCollector.isChargingRestTime(254, 59));
    }

    @Test
    public void notAvailableIsNotATime() {
        assertFalse(BydDataCollector.isChargingRestTime(255, 255));
        assertFalse(BydDataCollector.isChargingRestTime(255, 0));
        assertFalse(BydDataCollector.isChargingRestTime(1, 255));
        assertFalse(BydDataCollector.isChargingRestTime(1, 60));
        assertFalse(BydDataCollector.isChargingRestTime(-1, 0));
    }
}
