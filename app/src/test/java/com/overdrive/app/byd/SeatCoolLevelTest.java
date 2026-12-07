package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class SeatCoolLevelTest {

    @Test
    public void sdkValuesMapToLevelsUpToMax() {
        assertEquals(0, BydDataCollector.seatCoolLevel(1));
        assertEquals(2, BydDataCollector.seatCoolLevel(3));
        assertEquals(3, BydDataCollector.seatCoolLevel(4));
    }

    @Test
    public void otherSdkValuesAreUnknown() {
        assertEquals(-1, BydDataCollector.seatCoolLevel(0));
        assertEquals(-1, BydDataCollector.seatCoolLevel(5));
        assertEquals(-1, BydDataCollector.seatCoolLevel(65535));
    }

    @Test
    public void bothFrontSeatsMustReportTheSameRange() {
        assertEquals(3, SeatVentilationRange.frontMax(3, 3));
        assertEquals(SeatVentilationRange.NO_RANGE, SeatVentilationRange.frontMax(3, 2));
        assertEquals(SeatVentilationRange.NO_RANGE, SeatVentilationRange.frontMax(3, null));
        assertEquals(SeatVentilationRange.NO_RANGE, SeatVentilationRange.frontMax(0, 0));
    }
}
