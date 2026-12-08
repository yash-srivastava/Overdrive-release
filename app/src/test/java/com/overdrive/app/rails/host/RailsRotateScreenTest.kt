package com.overdrive.app.rails.host

import com.overdrive.app.byd.routing.VehicleCommandRouter
import com.overdrive.app.mqtt.VehicleControlCatalog
import com.overdrive.rails.VehicleCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar's Rotate screen key through core's rails: the vehicle-control catalog's centre-screen orientation, toggled as
 * key mapping toggles it (one command cache for both), with nothing to read back, and answered like the API paths so
 * the runner reports the router's outcome (unsupported, refused while driving, failed).
 */
class RailsRotateScreenTest {
    private fun rotate(): VehicleCommand = VehicleCommand.of(VehicleCommand.ROTATE_SCREEN)

    @Test
    fun theRotateKeyRunsTheCatalogsOrientationToggle() {
        val r = RailsCommandRunner.route(rotate())
        assertNotNull(r)
        assertEquals("catalog:infotainment_rotation", r!!.path)
        assertEquals("toggle", r.body)
        // The car screen itself asks: no Face ID or fingerprint gate.
        assertNull(r.gate)
        // The car reports no orientation: its acceptance is the answer, at once.
        assertEquals(0L, r.readbackMs)
        assertFalse(r.carConfirms)
        // The catalog entity the route names exists, with the orientations the toggle moves between.
        val entity = VehicleControlCatalog.get(RailsCommandRunner.ROTATION_CONTROL)
        assertNotNull(entity)
        assertEquals(listOf("horizontal", "vertical"), entity!!.options)
    }

    @Test
    fun argumentsTheKeyNeverSendsAreInvalid() {
        for (bad in listOf(VehicleCommand.of(VehicleCommand.ROTATE_SCREEN).apply { intArg = 1 },
                VehicleCommand.of(VehicleCommand.ROTATE_SCREEN).apply { intArg2 = 2 })) {
            try {
                RailsCommandRunner.route(bad)
                throw AssertionError("accepted $bad")
            } catch (expected: IllegalArgumentException) {
                // STATUS_INVALID to the launcher.
            }
        }
    }

    @Test
    fun itIsAControlOfItsOwn() {
        val control = RailsCommandRunner.controlOf(rotate())
        assertEquals(control, RailsCommandRunner.controlOf(rotate()))
        for (other in intArrayOf(VehicleCommand.LOCK, VehicleCommand.TRUNK_OPEN, VehicleCommand.WINDOWS_CLOSE,
                VehicleCommand.FLASH_LIGHTS, VehicleCommand.CLIMATE_ON, VehicleCommand.CLIMATE_SET_TEMP,
                VehicleCommand.CLIMATE_SET_FAN, VehicleCommand.CLIMATE_SET_RECIRC, VehicleCommand.SEAT_SET_HEAT)) {
            assertNotEquals(VehicleCommand.typeName(other), control, RailsCommandRunner.controlOf(VehicleCommand.of(other)))
        }
    }

    @Test
    fun aControlTheCatalogLacksIsUnsupported() {
        val reply = RailsCommandRunner.DaemonVehicle.runCatalog("no_such_control", "toggle")
        assertFalse(reply.getBoolean("success"))
        assertEquals("not_supported", reply.getString("outcome"))
    }

    @Test
    fun repliesReadAsTheApiPathsDo() {
        val ok = RailsCommandRunner.DaemonVehicle.catalogReply(true, "success", "Sent to the car")
        assertTrue(ok.getBoolean("success"))
        assertEquals("success", ok.getString("outcome"))
        assertEquals("Sent to the car", ok.getString("message"))
        assertFalse(ok.has("error"))
        // The runner reads a refusal's outcome: blocked_driving, not_supported, or anything else as a failure.
        val refused = RailsCommandRunner.DaemonVehicle.catalogReply(false,
            VehicleCommandRouter.Outcome.BLOCKED_DRIVING.name.lowercase(), "Not while driving")
        assertFalse(refused.getBoolean("success"))
        assertEquals("blocked_driving", refused.getString("outcome"))
        assertEquals("Not while driving", refused.getString("error"))
        assertEquals("not_supported", VehicleCommandRouter.Outcome.NOT_SUPPORTED.name.lowercase())
    }

    @Test
    fun theToggleTurnsFromWhatReachedTheCar() {
        val entity = VehicleControlCatalog.get(RailsCommandRunner.ROTATION_CONTROL)!!
        fun toggle(): VehicleControlCatalog.ControlAction = entity.toAction(null, RailsCommandRunner.TOGGLE, null)!!
        fun rotation(a: VehicleControlCatalog.ControlAction) =
            (a.command as VehicleCommandRouter.InfotainmentRotationCommand).rotation

        val first = toggle()
        first.commitIfAttempted(VehicleCommandRouter.Outcome.SUCCESS)
        val second = toggle()
        assertNotEquals("a toggle that reached the car turns the next one the other way", rotation(first), rotation(second))
        // A press the car never got leaves the next toggle where it was.
        second.commitIfAttempted(VehicleCommandRouter.Outcome.NOT_SUPPORTED)
        assertEquals(rotation(second), rotation(toggle()))
        second.commitIfAttempted(VehicleCommandRouter.Outcome.BLOCKED_DRIVING)
        assertEquals(rotation(second), rotation(toggle()))
        // One the car took (even without confirming it) does move it.
        second.commitIfAttempted(VehicleCommandRouter.Outcome.FAILED)
        assertEquals(rotation(first), rotation(toggle()))
    }
}
