package com.overdrive.rails

import android.os.Parcel
import com.overdrive.rails.bar.BarContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar's Rotate screen key: a vehicle command of its own between the launcher and core (the unit tests' byte-exact
 * Parcel stand-in), new to the basic types, named in logs, and announced by the bar contract's version so a launcher
 * shows the key only with a core that runs it.
 */
class VehicleCommandRotateScreenTest {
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
    fun theRotateCommandCrossesTheRailsWhole() {
        val c = VehicleCommand.of(VehicleCommand.ROTATE_SCREEN)
        c.requestId = 41L
        val back = roundTrip(c)
        assertEquals(VehicleCommand.ROTATE_SCREEN, back.type)
        assertEquals(41L, back.requestId)
        assertEquals(0, back.intArg)
        assertEquals(0, back.intArg2)
        assertTrue(back.floatArg.isNaN())
    }

    @Test
    fun itIsANewTypeWithItsOwnName() {
        val taken = intArrayOf(VehicleCommand.LOCK, VehicleCommand.UNLOCK, VehicleCommand.TRUNK_OPEN,
            VehicleCommand.TRUNK_CLOSE, VehicleCommand.WINDOWS_CLOSE, VehicleCommand.WINDOWS_VENT,
            VehicleCommand.FLASH_LIGHTS, VehicleCommand.FIND_CAR, VehicleCommand.CLIMATE_ON, VehicleCommand.CLIMATE_OFF,
            VehicleCommand.CLIMATE_SET_TEMP)
        for (t in taken) assertNotEquals(t, VehicleCommand.ROTATE_SCREEN)
        // Not one of the full climate controls (100..199), whose routes a core may lack one by one.
        assertTrue(VehicleCommand.ROTATE_SCREEN < VehicleCommand.CLIMATE_SET_FAN)
        assertEquals("rotate-screen", VehicleCommand.typeName(VehicleCommand.ROTATE_SCREEN))
        assertTrue(VehicleCommand.of(VehicleCommand.ROTATE_SCREEN).toString().contains("rotate-screen"))
    }

    @Test
    fun theBarContractSaysWhichCoresRunIt() {
        // A core states its bar contract version in BarState; 5 is the first that routes the command.
        assertEquals(5, BarContract.VERSION_ROTATE_SCREEN)
        assertTrue(BarContract.VERSION >= BarContract.VERSION_ROTATE_SCREEN)
        assertEquals(BarContract.VERSION, com.overdrive.rails.bar.BarState().version)
    }
}
