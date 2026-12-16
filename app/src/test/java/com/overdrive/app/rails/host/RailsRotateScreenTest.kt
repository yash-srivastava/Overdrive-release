package com.overdrive.app.rails.host

import com.overdrive.app.byd.BydDataCollector
import com.overdrive.app.byd.ScreenOrientation
import com.overdrive.app.byd.routing.VehicleCommandRouter
import com.overdrive.app.mqtt.VehicleControlCatalog
import com.overdrive.app.rails.bar.RotateSupport
import com.overdrive.app.rails.widgets.DebugCarHooks
import com.overdrive.rails.VehicleCommand
import com.overdrive.rails.VehicleSnapshot
import com.overdrive.rails.widgets.WidgetsState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar's Rotate screen key through core's rails: the vehicle-control catalog's centre-screen orientation, toggled
 * as key mapping toggles it, from where the screen really stands (else the command cache), confirmed when the screen
 * reads the other way, and answered like the API paths so the runner reports the router's outcome. A failed setter or
 * no route marks the screen as one that doesn't turn.
 */
class RailsRotateScreenTest {
    private val horizontal = BydDataCollector.PAD_ROTATION_HORIZONTAL
    private val vertical = BydDataCollector.PAD_ROTATION_VERTICAL
    private var screen = ScreenOrientation.UNKNOWN

    private fun rotate(): VehicleCommand = VehicleCommand.of(VehicleCommand.ROTATE_SCREEN)

    private val entity get() = VehicleControlCatalog.get(RailsCommandRunner.ROTATION_CONTROL)!!

    private fun toggle(): VehicleControlCatalog.ControlAction = entity.toAction(null, RailsCommandRunner.TOGGLE, null)!!

    private fun rotation(a: VehicleControlCatalog.ControlAction) =
        (a.command as VehicleCommandRouter.InfotainmentRotationCommand).rotation

    /** The screen stands [o] (a ScreenOrientation value) from now on. */
    private fun screenReads(o: Int) {
        screen = o
        ScreenOrientation.overrideForTests { screen }
    }

    /** The command cache holds [r] (what was last asked for), as after a turn that reached the car. */
    private fun cacheHolds(r: Int) {
        screenReads(ScreenOrientation.UNKNOWN)
        var a = toggle()
        if (rotation(a) != r) {
            a.commitIfAttempted(VehicleCommandRouter.Outcome.SUCCESS)
            a = toggle()
        }
        a.commitIfAttempted(VehicleCommandRouter.Outcome.SUCCESS)
        assertNotEquals(r, rotation(toggle()))
    }

    @After
    fun putTheDeviceBack() {
        ScreenOrientation.overrideForTests(null)
        RotateSupport.get().clear()
    }

    @Test
    fun theRotateKeyRunsTheCatalogsOrientationToggle() {
        val r = RailsCommandRunner.route(rotate())
        assertNotNull(r)
        assertEquals("catalog:infotainment_rotation", r!!.path)
        assertEquals("toggle", r.body)
        // The car screen itself asks: no Face ID or fingerprint gate.
        assertNull(r.gate)
        // Confirmed when the screen stands the other way within a few seconds (accepted where it can't be read).
        assertEquals(RailsCommandRunner.ROTATE_READBACK_MS, r.readbackMs)
        assertTrue(r.readbackMs in 5_000L..15_000L)
        assertFalse(r.carConfirms)
        // The catalog entity the route names exists, with the orientations the toggle moves between.
        assertEquals(listOf("horizontal", "vertical"), entity.options)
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
    fun anUprightStartTurnsToLandscapeFirst() {
        // A core restart forgets what it last asked for; the screen says where it stands. Whatever the cache holds,
        // the first toggle on an upright screen lays it down, and on a landscape one stands it up.
        for (cached in listOf(horizontal, vertical)) {
            cacheHolds(cached)
            screenReads(ScreenOrientation.UPRIGHT)
            assertEquals(horizontal, rotation(toggle()))
            screenReads(ScreenOrientation.LANDSCAPE)
            assertEquals(vertical, rotation(toggle()))
        }
    }

    @Test
    fun bydsOwnKeyInBetweenDoesNotPutTheToggleOutOfStep() {
        // We stood the screen up; BYD's own bar laid it down again. The cache alone would ask for landscape (nothing
        // would move); the screen's own reading asks for upright.
        screenReads(ScreenOrientation.LANDSCAPE)
        val up = toggle()
        assertEquals(vertical, rotation(up))
        up.commitIfAttempted(VehicleCommandRouter.Outcome.SUCCESS)
        // BYD's key laid it down again: the cache says "vertical was last", the screen says landscape.
        screenReads(ScreenOrientation.LANDSCAPE)
        assertEquals(vertical, rotation(toggle()))
        // Without the screen's reading the cache alone would have asked for landscape again.
        screenReads(ScreenOrientation.UNKNOWN)
        assertEquals(horizontal, rotation(toggle()))
        // And standing up by BYD's key after we laid it down: our next turn lays it down.
        cacheHolds(horizontal)
        screenReads(ScreenOrientation.UPRIGHT)
        assertEquals(horizontal, rotation(toggle()))
    }

    @Test
    fun anUnknownOrientationKeepsTheCommandCache() {
        // No physical orientation and no display size: as before, a toggle turns from what reached the car.
        screenReads(ScreenOrientation.UNKNOWN)
        val first = toggle()
        first.commitIfAttempted(VehicleCommandRouter.Outcome.SUCCESS)
        val second = toggle()
        assertNotEquals("a toggle that reached the car turns the next one the other way", rotation(first), rotation(second))
        // A press the car never got leaves the next toggle where it was; one it took (even unconfirmed) moves it.
        second.commitIfAttempted(VehicleCommandRouter.Outcome.NOT_SUPPORTED)
        assertEquals(rotation(second), rotation(toggle()))
        second.commitIfAttempted(VehicleCommandRouter.Outcome.BLOCKED_DRIVING)
        assertEquals(rotation(second), rotation(toggle()))
        second.commitIfAttempted(VehicleCommandRouter.Outcome.FAILED)
        assertEquals(rotation(first), rotation(toggle()))
    }

    @Test
    fun theTurnIsConfirmedOnlyWhenTheScreenStandsTheOtherWay() {
        val rb = RailsCommandRunner.DaemonVehicle::rotationReadback
        assertEquals(VehicleSnapshot.YES, rb(vertical, ScreenOrientation.UPRIGHT))
        assertEquals(VehicleSnapshot.NO, rb(vertical, ScreenOrientation.LANDSCAPE))
        assertEquals(VehicleSnapshot.YES, rb(horizontal, ScreenOrientation.LANDSCAPE))
        assertEquals(VehicleSnapshot.NO, rb(horizontal, ScreenOrientation.UPRIGHT))
        // Unreadable: nothing to say, so the runner keeps the car's acceptance.
        assertEquals(VehicleSnapshot.UNKNOWN, rb(vertical, ScreenOrientation.UNKNOWN))
        assertEquals(VehicleSnapshot.UNKNOWN, rb(0, ScreenOrientation.UPRIGHT))
        // The runner's own read-back reads the screen for the orientation the reply says was asked for.
        val v = RailsCommandRunner.DaemonVehicle()
        screenReads(ScreenOrientation.UPRIGHT)
        assertEquals(VehicleSnapshot.YES, v.readback(rotate(), JSONObject().put("rotation", vertical)))
        assertEquals(VehicleSnapshot.NO, v.readback(rotate(), JSONObject().put("rotation", horizontal)))
        screenReads(ScreenOrientation.UNKNOWN)
        assertEquals(VehicleSnapshot.UNKNOWN, v.readback(rotate(), JSONObject().put("rotation", horizontal)))
    }

    /** A debug car that answers the rotation with [outcome] and keeps what it was asked. */
    private class Car(private val outcome: String) : DebugCarHooks {
        var asked: JSONObject? = null
        override fun active() = true
        override fun sample(out: VehicleSnapshot, nowUptimeMs: Long) = Unit
        override fun execute(path: String, body: String): JSONObject {
            assertEquals(RailsCommandRunner.ROTATION_ROUTE, path)
            asked = JSONObject(body)
            return RailsCommandRunner.DaemonVehicle.catalogReply(outcome == "success", outcome, outcome)
        }
        override fun readback(c: VehicleCommand, reply: JSONObject?) = VehicleSnapshot.UNKNOWN
        override fun fill(out: WidgetsState, nowWallMs: Long) = Unit
        override fun act(action: Int, arg: Int, text: String?) = Unit
    }

    @Test
    fun theRotationGoesWhereTheScreenSaysAndTheReplyCarriesIt() {
        screenReads(ScreenOrientation.UPRIGHT)
        val car = Car("success")
        val reply = RailsCommandRunner.DaemonVehicle.rotate(RailsCommandRunner.TOGGLE, car)
        assertEquals(horizontal, car.asked!!.getInt("rotation"))
        assertTrue(reply.getBoolean("success"))
        assertEquals(horizontal, reply.getInt("rotation"))
        assertFalse(RotateSupport.get().unsupported())
    }

    @Test
    fun aFailedSetterOrNoRouteMarksTheScreenAndATurnClearsIt() {
        screenReads(ScreenOrientation.LANDSCAPE)
        for (outcome in listOf("failed", "not_supported")) {
            RotateSupport.get().clear()
            val reply = RailsCommandRunner.DaemonVehicle.rotate(RailsCommandRunner.TOGGLE, Car(outcome))
            assertFalse(reply.getBoolean("success"))
            assertEquals(outcome, reply.getString("outcome"))
            assertTrue(outcome, RotateSupport.get().unsupported())
        }
        // A safety gate's refusal says nothing about the screen; a turn the car took clears the mark.
        RailsCommandRunner.DaemonVehicle.rotate(RailsCommandRunner.TOGGLE, Car("blocked_driving"))
        assertTrue(RotateSupport.get().unsupported())
        RailsCommandRunner.DaemonVehicle.rotate(RailsCommandRunner.TOGGLE, Car("success"))
        assertFalse(RotateSupport.get().unsupported())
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
        // A debug car's outcome names map back onto the router's.
        assertEquals(VehicleCommandRouter.Outcome.NOT_SUPPORTED, RailsCommandRunner.DaemonVehicle.outcomeOf("not_supported"))
        assertEquals(VehicleCommandRouter.Outcome.SUCCESS, RailsCommandRunner.DaemonVehicle.outcomeOf("success"))
        assertNull(RailsCommandRunner.DaemonVehicle.outcomeOf("something else"))
    }
}
