package com.overdrive.app.rails.host

import com.overdrive.rails.VehicleCommand
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** lights: when core asks the car about its light switches. */
class LightsReadTest {
    private val yes = VehicleSnapshot.YES
    private val no = VehicleSnapshot.NO
    private val unknown = VehicleSnapshot.UNKNOWN
    private val now = 100_000L

    private fun due(shown: Boolean, refresh: Boolean = false, acc: Boolean = true, onScreen: Int = yes, ago: Long) =
        DaemonVehicleSource.lightsDue(shown, refresh, acc, onScreen, now, now - ago)

    @Test
    fun anOpenPanelReadsThemEverySecondAndAtOnceAfterAChange() {
        assertFalse(due(shown = true, ago = 900))
        assertTrue(due(shown = true, ago = 1_000))
        assertTrue("it just opened, or a command ended", due(shown = true, refresh = true, ago = 10))
        assertTrue("with the car off too", due(shown = true, acc = false, ago = 1_000))
    }

    @Test
    fun withoutAPanelTheyAreLeftAlone() {
        assertFalse(due(shown = false, ago = 3_600_000))
        assertFalse("a command of another control", due(shown = false, refresh = true, ago = 3_600_000))
    }

    @Test
    fun aCarThatHasNotSaidWhereItsLightsAreSwitchedIsAskedNowAndThen() {
        for (said in listOf(unknown, no)) {
            assertFalse(due(shown = false, onScreen = said, ago = 14_000))
            assertTrue(due(shown = false, onScreen = said, ago = 15_000))
            assertFalse("only while it is on", due(shown = false, acc = false, onScreen = said, ago = 3_600_000))
        }
    }

    @Test
    fun diLink5sSwitchesAreTakenAtTheCarsWord() {
        for (t in listOf(VehicleCommand.HEADLIGHTS, VehicleCommand.REAR_FOG_LAMP, VehicleCommand.DAYTIME_LIGHTS)) {
            assertTrue(RailsCommandRunner.DaemonVehicle.di5Unreadable(t, true))
            assertFalse(RailsCommandRunner.DaemonVehicle.di5Unreadable(t, false))
        }
    }
}
