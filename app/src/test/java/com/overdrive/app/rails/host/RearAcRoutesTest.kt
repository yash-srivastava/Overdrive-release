package com.overdrive.app.rails.host

import com.overdrive.rails.VehicleCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * rear-ac: the launcher's rear controls go to the climate API's own rear actions, each a control of its own (a level never
 * replaces a waiting "on"), and are watched for as long as the car takes: about five seconds on the M6.
 */
class RearAcRoutesTest {
    private fun rear(type: Int, v: Int) = VehicleCommand(type).apply { intArg = v }
    private fun body(c: VehicleCommand) = RailsCommandRunner.route(c)!!.also { assertEquals("/api/vehicle/climate", it.path) }.body

    @Test
    fun eachGoesToItsAction() {
        assertEquals("{\"action\":\"rear_power_on\"}", body(rear(VehicleCommand.CLIMATE_SET_REAR, 1)))
        assertEquals("{\"action\":\"rear_power_off\"}", body(rear(VehicleCommand.CLIMATE_SET_REAR, 0)))
        assertEquals("{\"action\":\"set_rear_fan\",\"fan\":3}", body(rear(VehicleCommand.CLIMATE_SET_REAR_FAN, 3)))
        assertEquals("{\"action\":\"rear_lock_on\"}", body(rear(VehicleCommand.CLIMATE_SET_REAR_LOCK, 1)))
        assertEquals("{\"action\":\"rear_lock_off\"}", body(rear(VehicleCommand.CLIMATE_SET_REAR_LOCK, 0)))
    }

    @Test
    fun theyAreWatchedLongerThanTheCarTakes() {
        for (t in types) assertTrue(RailsCommandRunner.route(rear(t, 1))!!.readbackMs >= 10_000L)
    }

    @Test
    fun badArgumentsAreRefused() {
        val bad = listOf(rear(VehicleCommand.CLIMATE_SET_REAR, 2), rear(VehicleCommand.CLIMATE_SET_REAR, -1),
            rear(VehicleCommand.CLIMATE_SET_REAR_FAN, 0), rear(VehicleCommand.CLIMATE_SET_REAR_FAN, 8),
            rear(VehicleCommand.CLIMATE_SET_REAR_LOCK, 3))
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
    fun theyAreControlsOfTheirOwnWithTheirOwnNames() {
        val ids = types.map { RailsCommandRunner.controlOf(rear(it, 1)) } + RailsCommandRunner.controlOf(rear(VehicleCommand.CLIMATE_SET_FAN, 1)) +
            RailsCommandRunner.controlOf(VehicleCommand.of(VehicleCommand.CLIMATE_ON))
        assertEquals("no two share one", ids.size, ids.toSet().size)
        assertEquals(listOf("climate-rear", "climate-rear-fan", "climate-rear-lock"), types.map { VehicleCommand.typeName(it) })
        for (t in types) {
            assertTrue("a core without a route answers UNSUPPORTED", t in 100..199)
            assertNotEquals(VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION, t)
        }
    }

    private val types = listOf(VehicleCommand.CLIMATE_SET_REAR, VehicleCommand.CLIMATE_SET_REAR_FAN, VehicleCommand.CLIMATE_SET_REAR_LOCK)
}
