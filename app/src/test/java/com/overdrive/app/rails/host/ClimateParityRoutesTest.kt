package com.overdrive.app.rails.host

import com.overdrive.rails.VehicleCommand
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * climate-parity: the launcher's climate behaves as the car's own. Its power key turns the climate on with the car's last
 * settings (no setpoint written, so LO, HI or 26 stay), steps sent while one is on its way add up in the car's own
 * notches (a Fahrenheit car lost every other one), and BYD's MAX reads back and rides the rails.
 */
class ClimateParityRoutesTest {
    private fun step(deltaC: Float) = VehicleCommand(VehicleCommand.CLIMATE_STEP_TEMP).also { it.intArg = 1; it.floatArg = deltaC }

    @Test
    fun aPowerKeyKeepsTheCarsOwnSettings() {
        val on = RailsCommandRunner.route(VehicleCommand.climateOn(Float.NaN))!!
        assertEquals("/api/vehicle/climate", on.path)
        assertEquals("{\"action\":\"resume\"}", on.body)
        // a temperature asked for (a Launcher Mode's range) still sets it, as before
        val at = RailsCommandRunner.route(VehicleCommand.climateOn(22f))!!
        assertEquals("{\"action\":\"power_on\",\"temp\":22.0}", at.body)
    }

    @Test
    fun resumeIsTheCarsOwnPowerKeyLocalAndWhileDrivingToo() {
        val r = com.overdrive.app.byd.routing.VehicleCommandRouter.ClimateResumeCommand()
        assertEquals("climate-resume", r.name())
        // the cloud's OPENAIR always sends a temperature: the car's own settings are a local switch only
        assertEquals(com.overdrive.app.byd.routing.VehicleCommandRouter.Capability.NONE, r.cloudCapability())
        assertEquals(com.overdrive.app.byd.routing.VehicleCommandRouter.Capability.AVAILABLE, r.sdkCapability())
        assertEquals(com.overdrive.app.byd.routing.VehicleCommandRouter.RoutePreference.SDK_ONLY, r.defaultPreference())
        // as climate on: never held back while driving
        assertEquals(com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand.MotionSafety.UNRESTRICTED, r.motionSafety())
    }

    @Test
    fun quickStepsAddUpInTheCarsNotches() {
        // Celsius: a notch is a degree, as before
        val c = RailsCommandRunner.merge(step(1f), step(1f))!!
        assertEquals(2f, c.floatArg, 0f)
        assertEquals("{\"action\":\"step_temp\",\"zone\":1,\"delta\":2}", RailsCommandRunner.route(c)!!.body)
        // Fahrenheit: a notch is 5/9 °C; two were 1.11 °C, one notch to the car. Now two, and four are four
        val f2 = RailsCommandRunner.merge(step(5f / 9f), step(5f / 9f))!!
        assertEquals("{\"action\":\"step_temp\",\"zone\":1,\"delta\":2}", RailsCommandRunner.route(f2)!!.body)
        var f = step(5f / 9f)
        repeat(3) { f = RailsCommandRunner.merge(f, step(5f / 9f))!! }
        assertEquals("{\"action\":\"step_temp\",\"zone\":1,\"delta\":4}", RailsCommandRunner.route(f)!!.body)
        // a step back cancels one
        assertNull(RailsCommandRunner.merge(step(5f / 9f), step(-5f / 9f)))
        assertEquals(1f, RailsCommandRunner.merge(f2, step(-5f / 9f))!!.floatArg, 0f)
        // the notches of a step already checked, without throwing
        assertEquals(1, RailsCommandRunner.notchesOf(5f / 9f))
        assertEquals(-1, RailsCommandRunner.notchesOf(-0.2f))
        assertEquals(3, RailsCommandRunner.notchesOf(3f))
        assertEquals(0, RailsCommandRunner.notchesOf(Float.NaN))
        assertEquals(0, RailsCommandRunner.notchesOf(0f))
    }

    @Test
    fun maxReadsBackWhereTheCarReportsIt() {
        val on = RailsCommandRunner.route(VehicleCommand.climateSwitch(VehicleCommand.CLIMATE_SET_MAX_COOL, true))!!
        assertEquals("{\"action\":\"max_cool_on\"}", on.body)
        // a read-back window (a car that can't say confirms on acceptance when it ends)
        assertTrue(on.readbackMs > 0L)
        val off = RailsCommandRunner.route(VehicleCommand.climateSwitch(VehicleCommand.CLIMATE_SET_MAX_COOL, false))!!
        assertEquals("{\"action\":\"max_cool_off\"}", off.body)
    }

    @Test
    fun maxRidesTheRailsWhileTheReadingIsCurrent() {
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.maxCool(1, true))
        assertEquals(VehicleSnapshot.NO, DaemonVehicleSource.maxCool(0, true))
        // a legacy car's stale snapshot while it is off, and anything but 0 or 1 (DiLink 5's -1 and -10): unknown
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.maxCool(1, false))
        for (raw in intArrayOf(-1, -10, 2, 65535, com.overdrive.app.byd.BydVehicleData.UNAVAILABLE)) {
            assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.maxCool(raw, true))
        }
    }
}
