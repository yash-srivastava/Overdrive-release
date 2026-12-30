package com.overdrive.app.rails.widgets

import com.overdrive.app.automation.Automations
import com.overdrive.app.automation.action.ApiAction
import com.overdrive.app.automation.action.VehicleControlAction
import com.overdrive.glasskit.car.CarControls
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Car controls run automation actions: every control, with every arg it takes, names an action of the automation
 * catalog with variables that action accepts as a saved automation's (its own validation), and nothing else runs.
 */
class CarControlRoutesTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun harness() {
            System.setProperty("overdrive.automation.home",
                java.nio.file.Files.createTempDirectory("overdrive-control-routes").toString())
            val cfg = com.overdrive.app.logging.DaemonLogger.Config()
            cfg.enableConsoleLog = false
            cfg.enableFileLog = false
            cfg.enableStdoutLog = true
            com.overdrive.app.logging.DaemonLogger.configure(cfg)
        }

        /** Every arg control [c] takes. */
        fun args(c: CarControls.Control): List<Int> = when (c.kind) {
            CarControls.Kind.TAP -> listOf(1)
            CarControls.Kind.TOGGLE -> listOf(0, 1)
            CarControls.Kind.CYCLE -> c.options.indices.toList()
            CarControls.Kind.STEP -> if (c.relative) listOf(-1, 1) else (c.min..c.max step c.step).toList()
        }
    }

    @Test
    fun everyControlRunsAnAutomationActionWithVariablesItAccepts() {
        for (c in CarControls.ALL) for (arg in args(c)) {
            val r = CarControlRoutes.of(c.id, arg, 21.5)
            assertNotNull("${c.id} $arg has no route", r)
            val action = Automations.getAction(r!!.action)
            assertNotNull("${c.id}: no automation action ${r.action}", action)
            assertTrue("${c.id}: ${r.action} is not a vehicle action", action is ApiAction || action is VehicleControlAction)
            // the very validation a saved automation's action meets
            val parsed = action!!.fromJson(JSONObject().put("type", r.action).put("variables", JSONObject(r.vars)))
            assertNotNull("${c.id} $arg: ${r.action} refuses ${r.vars}", parsed)
            if (action is VehicleControlAction) {
                assertNotNull("${c.id} $arg: no catalog entity for ${r.vars}", action.entityOf(parsed))
            } else {
                // every placeholder of its request is filled
                val req = (action as ApiAction).requestOf(parsed)
                assertNotNull("${c.id} $arg", req)
                assertTrue("${c.id} $arg: ${req!![0]} ${req[1]}", !req[0].contains("\${") && !req[1].contains("\${"))
            }
        }
    }

    @Test
    fun argsOutsideAControlsRangeHaveNoRoute() {
        assertNull(CarControlRoutes.of("climate", 2, Double.NaN))
        assertNull(CarControlRoutes.of("drive_mode", 4, Double.NaN))
        assertNull(CarControlRoutes.of("temperature", 2, Double.NaN))
        assertNull(CarControlRoutes.of("charge_limit", 52, Double.NaN))
        assertNull(CarControlRoutes.of("charge_limit", 105, Double.NaN))
        assertNull(CarControlRoutes.of("no_such_control", 1, Double.NaN))
    }

    @Test
    fun theRisksStepUpAsTheRailsDo() {
        assertEquals(CarControlRoutes.GATE_UNLOCK, CarControlRoutes.of("unlock", 1, Double.NaN)!!.gate)
        assertEquals(CarControlRoutes.GATE_UNLOCK, CarControlRoutes.of("locks", 0, Double.NaN)!!.gate)
        assertNull(CarControlRoutes.of("locks", 1, Double.NaN)!!.gate)
        assertEquals(CarControlRoutes.GATE_TRUNK_OPEN, CarControlRoutes.of("boot", 1, Double.NaN)!!.gate)
        assertNull(CarControlRoutes.of("boot", 0, Double.NaN)!!.gate)
    }

    @Test
    fun climateOnKeepsTheDialsSetting() {
        // to the whole degree the automation's action takes
        assertEquals(22, CarControlRoutes.of("climate", 1, 21.5)!!.vars["temp"])
        assertEquals(21, CarControlRoutes.of("climate", 1, 21.4)!!.vars["temp"])
        assertEquals(23, CarControlRoutes.of("climate", 1, 23.0)!!.vars["temp"])
        assertEquals(22, CarControlRoutes.of("climate", 1, Double.NaN)!!.vars["temp"])
        assertEquals(22, CarControlRoutes.of("climate", 1, 40.0)!!.vars["temp"])
        assertEquals("off", CarControlRoutes.of("climate", 0, 21.5)!!.vars["action"])
    }
}
