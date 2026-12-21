package com.overdrive.app.rails.host

import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * updnotice: core's own release check for the launcher's update notice runs only while an attached launcher's latest
 * snapshot (sent moments ago) says the car is on and parked: ACC on, gear P, standing.
 */
class RailsHostParkedOnTest {
    private val yes = VehicleSnapshot.YES
    private val p = VehicleSnapshot.GEAR_P

    @Test
    fun onlyAFreshParkedOnSnapshotWithALauncher() {
        assertTrue(RailsHost.parkedOn(1, 3_000L, yes, p, 0f))
        // in P with no fresh speed reading
        assertTrue(RailsHost.parkedOn(2, 0L, yes, p, Float.NaN))
        // no launcher attached: nothing to tell; a feed that stopped sending
        assertFalse(RailsHost.parkedOn(0, 3_000L, yes, p, 0f))
        assertFalse(RailsHost.parkedOn(1, 20_000L, yes, p, 0f))
        assertFalse(RailsHost.parkedOn(1, -1L, yes, p, 0f))
        // ACC off or unknown
        assertFalse(RailsHost.parkedOn(1, 3_000L, VehicleSnapshot.NO, p, 0f))
        assertFalse(RailsHost.parkedOn(1, 3_000L, VehicleSnapshot.UNKNOWN, p, 0f))
        // driving, reversing, a gear not known
        assertFalse(RailsHost.parkedOn(1, 3_000L, yes, VehicleSnapshot.GEAR_D, 0f))
        assertFalse(RailsHost.parkedOn(1, 3_000L, yes, VehicleSnapshot.GEAR_R, 0f))
        assertFalse(RailsHost.parkedOn(1, 3_000L, yes, VehicleSnapshot.UNKNOWN, 0f))
        // a car that reads P while it rolls
        assertFalse(RailsHost.parkedOn(1, 3_000L, yes, p, 4f))
    }
}
