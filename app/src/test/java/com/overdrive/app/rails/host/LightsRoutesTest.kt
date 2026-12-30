package com.overdrive.app.rails.host

import com.overdrive.app.byd.BydDataCollector
import com.overdrive.app.byd.routing.VehicleCommandRouter
import com.overdrive.rails.VehicleCommand
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * lights: the launcher's Lights panel goes through the router's own light commands, so "Off" keeps its driving gate; each
 * switch is a control of its own, and the car's own switch says whether it took it.
 */
class LightsRoutesTest {
    private fun command(type: Int, v: Int) = VehicleCommand(type).apply { intArg = v }
    private fun routed(c: VehicleCommand) = RailsCommandRunner.route(c)!!.let { RailsCommandRunner.lightsCommand(it.path, it.body) }

    @Test
    fun theHeadlightSwitchTakesItsFourPositions() {
        val modes = mapOf(VehicleSnapshot.HEADLIGHTS_OFF to BydDataCollector.HEADLIGHT_MODE_OFF,
            VehicleSnapshot.HEADLIGHTS_AUTO to BydDataCollector.HEADLIGHT_MODE_AUTO,
            VehicleSnapshot.HEADLIGHTS_POSITION to BydDataCollector.HEADLIGHT_MODE_PARKING,
            VehicleSnapshot.HEADLIGHTS_DIPPED to BydDataCollector.HEADLIGHT_MODE_LOW_BEAM)
        for ((asked, sent) in modes) {
            val c = routed(VehicleCommand.headlights(asked))
            assertEquals(sent, (c as VehicleCommandRouter.HeadlightModeCommand).mode)
        }
    }

    @Test
    fun onlyOffWaitsForPark() {
        val gate = VehicleCommandRouter.VehicleCommand.MotionSafety.BLOCK_WHILE_MOVING
        assertEquals(gate, routed(VehicleCommand.headlights(VehicleSnapshot.HEADLIGHTS_OFF))!!.motionSafety())
        val free = listOf(VehicleCommand.headlights(VehicleSnapshot.HEADLIGHTS_AUTO), VehicleCommand.headlights(VehicleSnapshot.HEADLIGHTS_POSITION),
            VehicleCommand.headlights(VehicleSnapshot.HEADLIGHTS_DIPPED), VehicleCommand.lamp(VehicleCommand.REAR_FOG_LAMP, true),
            VehicleCommand.lamp(VehicleCommand.REAR_FOG_LAMP, false), VehicleCommand.lamp(VehicleCommand.DAYTIME_LIGHTS, true))
        for (c in free) assertEquals("$c", VehicleCommandRouter.VehicleCommand.MotionSafety.UNRESTRICTED, routed(c)!!.motionSafety())
    }

    @Test
    fun theLampsGoOnAndOff() {
        for (on in listOf(true, false)) {
            assertEquals(on, (routed(VehicleCommand.lamp(VehicleCommand.REAR_FOG_LAMP, on)) as VehicleCommandRouter.RearFogLampCommand).on)
            assertEquals(on, (routed(VehicleCommand.lamp(VehicleCommand.DAYTIME_LIGHTS, on)) as VehicleCommandRouter.LightsCommand).drlOn)
        }
        assertNull("not a light", RailsCommandRunner.lightsCommand("lights:", "1"))
        assertNull(RailsCommandRunner.lightsCommand("lights:horn", "1"))
    }

    @Test
    fun badArgumentsAreRefused() {
        val bad = listOf(command(VehicleCommand.HEADLIGHTS, 0), command(VehicleCommand.HEADLIGHTS, 5),
            command(VehicleCommand.HEADLIGHTS, VehicleSnapshot.UNKNOWN), command(VehicleCommand.REAR_FOG_LAMP, 2),
            command(VehicleCommand.DAYTIME_LIGHTS, -1), command(VehicleCommand.HEADLIGHTS, 2).apply { intArg2 = 1 })
        for (c in bad) {
            try {
                RailsCommandRunner.route(c)
                fail("routed $c")
            } catch (expected: IllegalArgumentException) {
                // STATUS_INVALID to the launcher
            }
        }
    }

    @Test
    fun theCarsOwnSwitchConfirmsThem() {
        for (t in types) {
            val r = RailsCommandRunner.route(command(t, 1))!!
            // BYD's own panel looks again two seconds after a tap
            assertTrue("$t", r.readbackMs in 2_500L..5_000L)
            assertNull("no Face ID", r.gate)
        }
        val yes = VehicleSnapshot.YES
        val no = VehicleSnapshot.NO
        val none = com.overdrive.app.byd.BydVehicleData.UNAVAILABLE
        assertEquals(yes, RailsCommandRunner.lightsReadback(VehicleCommand.headlights(4), 4, none, none))
        assertEquals("the car stayed where it was", no, RailsCommandRunner.lightsReadback(VehicleCommand.headlights(4), 2, 1, 1))
        assertEquals(VehicleSnapshot.UNKNOWN, RailsCommandRunner.lightsReadback(VehicleCommand.headlights(4), none, 1, 1))
        val fog = VehicleCommand.lamp(VehicleCommand.REAR_FOG_LAMP, true)
        assertEquals(yes, RailsCommandRunner.lightsReadback(fog, none, 1, 0))
        assertEquals(no, RailsCommandRunner.lightsReadback(fog, none, 0, 1))
        val day = VehicleCommand.lamp(VehicleCommand.DAYTIME_LIGHTS, false)
        assertEquals(yes, RailsCommandRunner.lightsReadback(day, none, 1, 0))
        assertEquals(VehicleSnapshot.UNKNOWN, RailsCommandRunner.lightsReadback(day, 1, 0, none))
    }

    @Test
    fun theyAreControlsOfTheirOwnWithTheirOwnNames() {
        val others = listOf(VehicleCommand.of(VehicleCommand.LOCK), VehicleCommand.of(VehicleCommand.FLASH_LIGHTS),
            VehicleCommand.of(VehicleCommand.ROTATE_SCREEN), VehicleCommand.seatMemory(false, 1))
        val ids = types.map { RailsCommandRunner.controlOf(command(it, 1)) } + others.map { RailsCommandRunner.controlOf(it) }
        assertEquals("no two share one", ids.size, ids.toSet().size)
        assertEquals(listOf("headlights", "rear-fog-lamp", "daytime-lights"), types.map { VehicleCommand.typeName(it) })
        for (t in types) assertTrue("not a climate control", t < VehicleCommand.CLIMATE_SET_FAN)
        // the last position asked for wins while an earlier one waits
        val m = RailsCommandRunner.merge(VehicleCommand.headlights(1), VehicleCommand.headlights(4))
        assertEquals(4, m!!.intArg)
    }

    private val types = listOf(VehicleCommand.HEADLIGHTS, VehicleCommand.REAR_FOG_LAMP, VehicleCommand.DAYTIME_LIGHTS)
}
