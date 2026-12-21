package com.overdrive.rails

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * climate-vents: a side's vent mode and one vent's direction are two full climate controls between the launcher and
 * core. A direction's up angle rides an argument of its own appended to the command, which an older launcher never
 * sends (it reads 0) and an older core skips.
 */
class VehicleCommandAirVentTest {
    private fun roundTrip(c: VehicleCommand): VehicleCommand {
        val p = Parcel.obtain()
        c.writeToParcel(p, 0)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return VehicleCommand.CREATOR.createFromParcel(q)
    }

    @Test
    fun aSidesModeCrossesTheRailsWhole() {
        val c = VehicleCommand.airVentMode(VehicleSnapshot.SEAT_PASSENGER, VehicleSnapshot.AIR_VENT_AVOID)
        c.requestId = 7L
        val back = roundTrip(c)
        assertEquals(VehicleCommand.CLIMATE_SET_AIR_VENT_MODE, back.type)
        assertEquals(7L, back.requestId)
        assertEquals(VehicleSnapshot.SEAT_PASSENGER, back.intArg)
        assertEquals(VehicleSnapshot.AIR_VENT_AVOID, back.intArg2)
    }

    @Test
    fun aDirectionCarriesBothAngles() {
        val c = VehicleCommand.airVentDirection(VehicleSnapshot.AIR_VENT_PASSENGER_RIGHT, -23, 15)
        val back = roundTrip(c)
        assertEquals(VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION, back.type)
        assertEquals(VehicleSnapshot.AIR_VENT_PASSENGER_RIGHT, back.intArg)
        assertEquals(-23, back.intArg2)
        assertEquals(15, back.intArg3)
    }

    @Test
    fun anOlderLaunchersCommandReadsWithNoThirdArgument() {
        // requestId, type, intArg, intArg2, floatArg: a command as a launcher before climate-vents wrote it
        val p = Parcel.obtain()
        val start = ParcelGroups.begin(p)
        p.writeLong(9L); p.writeInt(VehicleCommand.SEAT_SET_HEAT); p.writeInt(1); p.writeInt(2); p.writeFloat(Float.NaN)
        ParcelGroups.end(p, start)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        val back = VehicleCommand.CREATOR.createFromParcel(q)
        assertEquals(VehicleCommand.SEAT_SET_HEAT, back.type)
        assertEquals(2, back.intArg2)
        assertTrue(back.floatArg.isNaN())
        assertEquals(0, back.intArg3)
    }

    @Test
    fun anOlderCoreFindsTheArgumentsItKnowsWhereTheyWere() {
        val c = VehicleCommand.airVentDirection(VehicleSnapshot.AIR_VENT_DRIVER_RIGHT, 3, -40)
        c.requestId = 12L
        c.floatArg = 1.5f
        val p = Parcel.obtain()
        c.writeToParcel(p, 0)
        p.setDataPosition(0)
        p.readInt() // the section's size
        assertEquals(12L, p.readLong())
        assertEquals(VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION, p.readInt())
        assertEquals(VehicleSnapshot.AIR_VENT_DRIVER_RIGHT, p.readInt())
        assertEquals(3, p.readInt())
        assertEquals(1.5f, p.readFloat(), 0f)
        assertEquals(-40, p.readInt()) // appended after them
    }

    @Test
    fun theyAreFullClimateControlsWithTheirOwnNames() {
        // a core without a route for one of 100..199 answers UNSUPPORTED, and the launcher draws its control off
        for (t in intArrayOf(VehicleCommand.CLIMATE_SET_AIR_VENT_MODE, VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION)) {
            assertTrue(t in 100..199)
            for (other in intArrayOf(VehicleCommand.SEAT_SET_HEAT, VehicleCommand.SEAT_SET_VENT,
                    VehicleCommand.CLIMATE_SET_AIRFLOW, VehicleCommand.CLIMATE_SET_FAN_ONLY)) assertNotEquals(other, t)
        }
        assertNotEquals(VehicleCommand.CLIMATE_SET_AIR_VENT_MODE, VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION)
        assertEquals("air-vent-mode", VehicleCommand.typeName(VehicleCommand.CLIMATE_SET_AIR_VENT_MODE))
        assertEquals("air-vent-direction", VehicleCommand.typeName(VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION))
        assertTrue(VehicleCommand.airVentDirection(0, 1, 2).toString().contains("/2"))
    }
}
