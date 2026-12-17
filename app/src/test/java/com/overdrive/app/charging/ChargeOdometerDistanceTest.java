package com.overdrive.app.charging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChargeOdometerDistanceTest {

    @Test
    public void usesPreviousEndOdometerWhenConsistent() {
        assertEquals(Integer.valueOf(150),
                ChargeOdometerDistance.kmSinceLastCharge(10_250, -1, 10_099, 10_100));
    }

    @Test
    public void fallsBackToPreviousStartWhenEndUnknown() {
        assertEquals(Integer.valueOf(151),
                ChargeOdometerDistance.kmSinceLastCharge(10_250, -1, 10_099, -1));
    }

    @Test
    public void ignoresPreviousEndRecordedAfterTheCarMoved() {
        // End snapshot later than this session's start: use the previous start instead.
        assertEquals(Integer.valueOf(151),
                ChargeOdometerDistance.kmSinceLastCharge(10_250, -1, 10_099, 10_400));
        // End below its own start is a bad read too.
        assertEquals(Integer.valueOf(151),
                ChargeOdometerDistance.kmSinceLastCharge(10_250, -1, 10_099, 9_000));
    }

    @Test
    public void currentEndStandsInForAMissingStart() {
        assertEquals(Integer.valueOf(50),
                ChargeOdometerDistance.kmSinceLastCharge(-1, 10_150, 10_100, 10_100));
    }

    @Test
    public void zeroDrivenBetweenChargesIsAValidReading() {
        assertEquals(Integer.valueOf(0),
                ChargeOdometerDistance.kmSinceLastCharge(10_100, 10_100, 10_100, 10_100));
    }

    @Test
    public void firstSessionHasNoPrevious() {
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(10_100, 10_100, -1, -1));
    }

    @Test
    public void unknownOrSentinelReadingsAreNeverZero() {
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(-1, -1, 10_000, 10_000));
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(0, 0, 10_000, 10_000));
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(10_000, -1, 0, 0));
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(0, 0, 0, 0));
        // BydVehicleData.UNAVAILABLE and other absurd values
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(Integer.MIN_VALUE, -1, 10_000, -1));
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(Integer.MAX_VALUE, -1, 10_000, -1));
        assertFalse(ChargeOdometerDistance.isValidOdometer(-5));
        assertTrue(ChargeOdometerDistance.isValidOdometer(1));
    }

    @Test
    public void negativeAndImplausibleGapsAreUnknown() {
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(9_000, -1, 10_000, -1));
        assertNull(ChargeOdometerDistance.kmSinceLastCharge(
                10_000 + ChargeOdometerDistance.MAX_PLAUSIBLE_KM, -1, 10_000, -1));
        assertEquals(Integer.valueOf(ChargeOdometerDistance.MAX_PLAUSIBLE_KM - 1),
                ChargeOdometerDistance.kmSinceLastCharge(
                        10_000 + ChargeOdometerDistance.MAX_PLAUSIBLE_KM - 1, -1, 10_000, -1));
    }
}
