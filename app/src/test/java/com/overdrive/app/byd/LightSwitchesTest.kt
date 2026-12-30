package com.overdrive.app.byd

import com.overdrive.app.byd.routing.DrivingSafetyGuard
import com.overdrive.app.byd.routing.VehicleCommandRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The head unit's own light switches: what the car's registers mean, and what goes back to them. */
class LightSwitchesTest {
    private val none = BydVehicleData.UNAVAILABLE

    @Test
    fun theRegistersAreBydsOwn() {
        assertEquals(1276153904, BydFeatureIds.INSTRUMENT_REAR_FOG_LAMPS_SWITCH_SET)
        assertEquals(1011875872, BydFeatureIds.INSTRUMENT_REAR_FOG_LAMPS_SWITCH_STATE)
        assertEquals(321912867, BydFeatureIds.LIGHT_KNOB_CURRENT_GEAR)
        // the switch is not the lamp itself, nor the headlight switch next to it
        assertNotEquals(BydFeatureIds.LIGHT_REAR_FOG_STATE, BydFeatureIds.INSTRUMENT_REAR_FOG_LAMPS_SWITCH_STATE)
        assertNotEquals(BydFeatureIds.INSTRUMENT_HEADLIGHT_CONTROL_SET, BydFeatureIds.INSTRUMENT_REAR_FOG_LAMPS_SWITCH_SET)
    }

    @Test
    fun theRearFogSwitchReadsOnOffOrNothing() {
        assertEquals(1, LightSwitches.rearFog(1))
        assertEquals(0, LightSwitches.rearFog(2))
        assertEquals(0, LightSwitches.rearFog(0))
        for (raw in intArrayOf(-1, 3, 65535, -10011, Int.MIN_VALUE, none)) assertEquals("$raw", none, LightSwitches.rearFog(raw))
        assertEquals(1, LightSwitches.rearFogCommand(true))
        assertEquals(2, LightSwitches.rearFogCommand(false))
    }

    @Test
    fun theScreenSwitchesTheLightsOnlyWithoutARingOnTheStalk() {
        assertEquals(1, LightSwitches.onScreen(7))
        for (position in 1..6) assertEquals("$position", 0, LightSwitches.onScreen(position))
        // a car that hasn't said yet, or can't
        for (raw in intArrayOf(0, -1, 8, 65535, Int.MIN_VALUE)) assertEquals("$raw", none, LightSwitches.onScreen(raw))
    }

    @Test
    fun theRearFogLampIsNeverHeldBackWhileDriving() {
        for (on in listOf(true, false)) {
            val c = VehicleCommandRouter.RearFogLampCommand(on)
            assertEquals("rear-fog-lamp", c.name())
            assertEquals(VehicleCommandRouter.VehicleCommand.MotionSafety.UNRESTRICTED, c.motionSafety())
            assertEquals(VehicleCommandRouter.RoutePreference.SDK_ONLY, c.defaultPreference())
            assertEquals(VehicleCommandRouter.Capability.NONE, c.cloudCapability())
        }
        assertEquals(DrivingSafetyGuard.GUARD_HEADLIGHT_OFF, VehicleCommandRouter.HeadlightModeCommand(1).motionSafetyGuardKey())
    }
}
