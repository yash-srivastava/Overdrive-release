package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SeatHeatSupportTest {

    @Test
    public void aRealLevelProvesTheHeater() {
        assertEquals(Boolean.TRUE, BydDataCollector.seatHeatSupportFromRead(1, false));
        assertEquals(Boolean.TRUE, BydDataCollector.seatHeatSupportFromRead(3, true));
    }

    @Test
    public void notAvailableWithTheCarOnMeansNoHeater() {
        assertEquals(Boolean.FALSE, BydDataCollector.seatHeatSupportFromRead(65535, true));
    }

    @Test
    public void anAsleepCarOrAnOddValueDecidesNothing() {
        assertNull(BydDataCollector.seatHeatSupportFromRead(65535, false));
        assertNull(BydDataCollector.seatHeatSupportFromRead(0, true));
        assertNull(BydDataCollector.seatHeatSupportFromRead(-10011, true));
    }
}
