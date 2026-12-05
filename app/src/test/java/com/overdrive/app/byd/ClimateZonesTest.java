package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The front climate's temperature zones as the launcher learns them: BYD's temperature-control register first (3 is
 * BYDAutoAcDevice.AC_TEMPCTRL_RANGE_SINGLE; 0 and 1 are sync on and off, only a two-zone climate has those), else both
 * setpoints reading. A missing passenger setpoint alone never makes a car single-zone.
 */
public class ClimateZonesTest {
    private static final int NA = BydVehicleData.UNAVAILABLE;

    @Test
    public void theControlRegisterDecides() {
        assertEquals(1, BydDataCollector.climateZones(BydDataCollector.AC_TEMPCTRL_RANGE_SINGLE, 22, NA));
        // A single-zone car that mirrors its one temperature into the passenger register is still single-zone.
        assertEquals(1, BydDataCollector.climateZones(3, 22, 22));
        assertEquals(2, BydDataCollector.climateZones(0, 22, 22));
        assertEquals(2, BydDataCollector.climateZones(1, 22, 24));
        assertEquals(2, BydDataCollector.climateZones(1, NA, NA));
    }

    @Test
    public void withoutTheRegisterBothSetpointsMeanTwo() {
        // DiLink 5 has no control register to read: driver and passenger setpoints both reading is a two-zone car.
        assertEquals(2, BydDataCollector.climateZones(NA, 22, 23));
        assertEquals(2, BydDataCollector.climateZones(NA, 72, 70)); // a Fahrenheit dial
        assertEquals(NA, BydDataCollector.climateZones(NA, 22, NA));
        assertEquals(NA, BydDataCollector.climateZones(NA, NA, NA));
        // Out-of-band values (0 is the setpoint API's "no value") read as missing.
        assertEquals(NA, BydDataCollector.climateZones(NA, 22, 0));
        assertEquals(NA, BydDataCollector.climateZones(7, 22, NA));
    }
}
