package com.overdrive.app.rails.widgets

import com.overdrive.app.byd.routing.VehicleCommandRouter
import com.overdrive.glasskit.car.CarControls
import com.overdrive.rails.CommandResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Car controls: what refuses a Home tile's control before its action runs (a Launcher Mode, the step-up rule, a car
 * without it, a bad argument), what its action's reply means (the car's driving gate, "not supported", …), and that a
 * control the car answered "not supported" is shown as such from then on.
 */
class CarControlRunnerTest {
    private class FakeCar : CarControlRunner.Car {
        var allowed = true
        var stepUp = false
        var capable = true
        var outcome = CarControlRunner.Outcome.confirmed("ok")
        val runs = ArrayList<CarControlRoutes.Route>()
        override fun setpointC() = 21.5
        override fun policyAllows(id: String) = allowed
        override fun stepUpBlocks(gate: String) = stepUp
        override fun run(route: CarControlRoutes.Route): CarControlRunner.Outcome { runs.add(route); return outcome }
        override fun capable(c: CarControls.Control) = capable
    }

    @Test
    fun aControlRunsItsActionAndIsConfirmed() {
        val car = FakeCar()
        val o = CarControlRunner(car).run("steering_heat", 1)
        assertEquals(CommandResult.PHASE_CONFIRMED, o.phase)
        assertEquals("steeringHeat", car.runs.single().action)
        assertEquals("on", car.runs.single().vars["action"])
    }

    @Test
    fun aLauncherModeRefusesItBeforeItRuns() {
        val car = FakeCar().apply { allowed = false }
        val o = CarControlRunner(car).run("lock", 1)
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_REFUSED, o.reason)
        assertTrue(car.runs.isEmpty())
    }

    @Test
    fun unlockingStepsUpWhileTheScreenIsControlledRemotely() {
        val car = FakeCar().apply { stepUp = true }
        val runner = CarControlRunner(car)
        assertEquals(CommandResult.REASON_STEP_UP, runner.run("unlock", 1).reason)
        assertEquals(CommandResult.REASON_STEP_UP, runner.run("boot", 1).reason)
        // locking and closing need no confirmation
        assertEquals(CommandResult.PHASE_CONFIRMED, runner.run("lock", 1).phase)
        assertEquals(CommandResult.PHASE_CONFIRMED, runner.run("boot", 0).phase)
    }

    @Test
    fun badArgumentsAndUnknownControlsNeverRun() {
        val car = FakeCar()
        val runner = CarControlRunner(car)
        assertEquals(CommandResult.REASON_INVALID, runner.run("climate", 7).reason)
        assertEquals(CommandResult.REASON_INVALID, runner.run("warp_drive", 1).reason)
        assertTrue(car.runs.isEmpty())
    }

    @Test
    fun aControlThisCarLacksIsRefusedAndListed() {
        val car = FakeCar().apply { capable = false }
        val runner = CarControlRunner(car)
        assertEquals(CommandResult.REASON_UNSUPPORTED, runner.run("sunroof", 1).reason)
        assertTrue(car.runs.isEmpty())
        assertTrue(runner.json().contains("\"id\":\"sunroof\",\"ok\":false"))
    }

    @Test
    fun notSupportedOnceIsRememberedAndAnnounced() {
        val car = FakeCar().apply { outcome = CarControlRunner.Outcome.reverted(CommandResult.REASON_UNSUPPORTED, "no") }
        val runner = CarControlRunner(car)
        val v = runner.version()
        runner.run("mirrors", 1)
        assertTrue(runner.version() > v)
        assertFalse(runner.supported(CarControls.of("mirrors")!!))
        // the next tap doesn't reach the car
        car.runs.clear()
        assertEquals(CommandResult.REASON_UNSUPPORTED, runner.run("mirrors", 0).reason)
        assertTrue(car.runs.isEmpty())
        val o = JSONObject(runner.json()).getJSONArray("controls")
        assertEquals(CarControls.ALL.size, o.length())
    }

    @Test
    fun theVehiclePathsRepliesBecomeTheBarsReasons() {
        assertEquals(CommandResult.PHASE_CONFIRMED, CarControlRunner.ofReply("HTTP/1.1 200 OK\r\n\r\n{\"success\":true}").phase)
        assertEquals(CommandResult.PHASE_CONFIRMED, CarControlRunner.ofReply("{\"starting\":true}").phase)
        assertEquals(CommandResult.REASON_BLOCKED,
            CarControlRunner.ofReply("HTTP/1.1 200 OK\r\n\r\n{\"success\":false,\"outcome\":\"blocked_driving\"}").reason)
        assertEquals(CommandResult.REASON_UNSUPPORTED,
            CarControlRunner.ofReply("{\"success\":false,\"outcome\":\"not_supported\",\"message\":\"no sunroof\"}").reason)
        assertEquals(CommandResult.REASON_STEP_UP, CarControlRunner.ofReply("{\"success\":false,\"error\":\"step_up_required\"}").reason)
        assertEquals(CommandResult.REASON_REFUSED, CarControlRunner.ofReply("HTTP/1.1 403 Forbidden\r\n\r\n{\"success\":false}").reason)
        assertEquals(CommandResult.REASON_NEEDS_POWER, CarControlRunner.ofReply("{\"success\":false,\"reason\":\"car_off\"}").reason)
        assertEquals(CommandResult.REASON_FAILED, CarControlRunner.ofReply(null).reason)
        assertEquals(CommandResult.REASON_FAILED, CarControlRunner.ofReply("{\"success\":false,\"error\":\"timeout\"}").reason)
    }

    @Test
    fun theRoutersOutcomesBecomeTheBarsReasons() {
        val path = VehicleCommandRouter.Path.SDK
        assertEquals(CommandResult.PHASE_CONFIRMED,
            CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.success(path, "ok", 0L)).phase)
        assertEquals(CommandResult.REASON_BLOCKED,
            CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.blocked("Not while driving")).reason)
        assertEquals(CommandResult.REASON_UNSUPPORTED,
            CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.notSupported("no")).reason)
        assertEquals(CommandResult.REASON_BUSY,
            CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.rateLimited("slow down", 0L)).reason)
        assertEquals(CommandResult.REASON_FAILED,
            CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.failed(path, "x", 0L, null)).reason)
        assertEquals(CommandResult.REASON_FAILED, CarControlRunner.ofRouter(null).reason)
    }

    @Test
    fun aRefusalCarriesTheCarsOwnWordsForItsTile() {
        val off = CarControlRunner.ofReply("{\"success\":false,\"outcome\":\"failed\",\"message\":\"Climate is off\"}")
        assertEquals(CommandResult.REASON_FAILED, off.reason)
        assertEquals("Climate is off", off.say)
        assertEquals("Not while driving",
            CarControlRunner.ofReply("{\"success\":false,\"outcome\":\"blocked_driving\",\"message\":\"Not while driving\"}").say)
        assertEquals("No sunroof", CarControlRunner.ofReply("{\"success\":false,\"outcome\":\"not_supported\",\"message\":\"No sunroof\"}").say)
        assertEquals("Already charging", CarControlRunner.ofReply("HTTP/1.1 409 Conflict\r\n\r\n{\"success\":false,\"message\":\"Already charging\"}").say)
        // a code or a diagnostic says nothing there (the tile has its own words)
        assertEquals("", CarControlRunner.ofReply("{\"success\":false,\"error\":\"timeout\"}").say)
        assertEquals("", CarControlRunner.ofReply(null).say)
        assertEquals("", CarControlRunner.ofReply("{\"success\":true,\"message\":\"Done\"}").say)
        // the router's display text
        assertEquals("Not while driving", CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.blocked("Not while driving")).say)
        assertEquals("", CarControlRunner.ofRouter(VehicleCommandRouter.CommandResult.success(VehicleCommandRouter.Path.SDK, "ok", 0L)).say)
        // one short line, never a link
        assertEquals("Climate is off", CarControlRunner.shown("  Climate\n is\toff "))
        assertEquals("", CarControlRunner.shown("see https://example.com"))
        assertEquals("", CarControlRunner.shown("x".repeat(65)))
        assertEquals("", CarControlRunner.shown(null))
    }
}
