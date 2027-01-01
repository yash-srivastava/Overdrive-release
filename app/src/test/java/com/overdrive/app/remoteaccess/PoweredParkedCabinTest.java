package com.overdrive.app.remoteaccess;

import android.car.VehicleGear;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PoweredParkedCabinTest {
    @Test public void wheelPositionCanSupplyAnAbsentAreaButCannotOverrideAConflictingOrFailedRead() {
        assertEquals(1, PoweredParkedCabin.driverArea(false, null, false));
        assertEquals(4, PoweredParkedCabin.driverArea(false, null, true));
        assertEquals(0, PoweredParkedCabin.driverArea(false, null, null));
        assertEquals(0, PoweredParkedCabin.driverArea(true, 1, true));
        assertEquals(0, PoweredParkedCabin.driverArea(true, null, true));
        assertEquals(0, PoweredParkedCabin.driverArea(true, 2, null));
        assertEquals(4, PoweredParkedCabin.driverArea(true, 4, null));
    }

    @Test public void vendorParkRequiresTimestampedDriverOccupancyAndRealDoorAccess() throws Exception {
        JSONObject vacant = PoweredParkedCabin.evidence(null, 4, true, 1, 141, 1, 213, 302);
        assertEquals(Boolean.FALSE, vacant.get("occupied"));
        assertEquals(141, vacant.getLong("parkNs"));
        assertEquals(213, vacant.getLong("seatNs"));
        assertEquals(Boolean.TRUE, PoweredParkedCabin.evidence(null, 4, false,
                VehicleGear.GEAR_PARK, 141, 2, 213, 302).get("occupied"));
        assertNull(PoweredParkedCabin.evidence(null, 4, true, 1, 0, 1, 213, 302));
        assertNull(PoweredParkedCabin.evidence(null, 4, true, 1, 141, null, 0, 302));
        assertNull(PoweredParkedCabin.evidence(null, 4, true, 1, 141, 0, 213, 302));
        assertNull(PoweredParkedCabin.evidence(null, 0, true, 1, 141, 1, 213, 302));
        assertFalse(PoweredParkedCabin.evidence("door_permission", 4, true, 1, 141, 1, 213, 302).has("occupied"));
        assertTrue(PoweredParkedCabin.evidence(null, 0, true, 4, 141, null, 0, 302).getBoolean("leftPark"));
        assertNull(PoweredParkedCabin.evidence(null, 4, true, 0, 141, 1, 213, 302));
    }
}
