package com.overdrive.app.rails.host

import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * seat-levels: what the launcher is told of each front seat's levels: core's decision (2, or 3 once the car proved a
 * third), and a seat reading its third level counts at once (VehicleSnapshotSeatTopParcelTest: on the wire).
 */
class SeatTopTest {
    private val u = VehicleSnapshot.UNKNOWN

    @Test
    fun aSeatReadingItsThirdLevelHasOne() {
        assertEquals(3, DaemonVehicleSource.seatTop(u, 3))
        assertEquals(3, DaemonVehicleSource.seatTop(2, 3))
        assertEquals(3, DaemonVehicleSource.seatTop(3, 0))
        assertEquals(2, DaemonVehicleSource.seatTop(2, 2))
        assertEquals(u, DaemonVehicleSource.seatTop(u, 1))
    }

    @Test
    fun aHeatingReadOfFourIsAFittedHeater() {
        val f = SeatFitment()
        f.read(0, true, 4, 0L) // BYD's SEAT_HEATING_LEVEL3
        assertEquals(VehicleSnapshot.YES, f.fitted(0, true))
        f.read(1, false, 4, 0L) // a seat's max cooling, as before
        assertEquals(VehicleSnapshot.YES, f.fitted(1, false))
    }
}
