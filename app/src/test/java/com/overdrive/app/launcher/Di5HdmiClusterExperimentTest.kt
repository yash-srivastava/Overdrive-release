package com.overdrive.app.launcher

import com.overdrive.app.launcher.dilink5.cluster.Di5HdmiExperimentDiagnostics
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** #1827: the opt-in HDMI cluster test mode for untested DiLink 5 HDMI head units. */
class Di5HdmiClusterExperimentTest {
    private class HeadUnit(val product: String?, val sdk: Int, val incremental: String?, val model: String?)

    private val sealion7 = HeadUnit("DX_BYD_AUTO", 30, "eng.scm.20260603.212028", "SL7")
    private val sealion7Sept = HeadUnit("DX_BYD_AUTO", 30, "eng.scm.20260920.214554", "SL7")
    private val shark = HeadUnit("DX_BYD_AUTO", 30, "eng.scm.20261015.101010", "BYD Shark 6")
    private val sharkOnAndroid13 = HeadUnit("DX_BYD_AUTO", 33, "eng.scm.20261015.101010", "BYD Shark 6")
    private val d50f = HeadUnit("DX_BYD_AUTO", 30, "eng.scm.20261015.101010", "D50F_LC")
    private val d50fTrinket = HeadUnit("trinket", 30, "eng.20260101", "D50F_LC")
    private val dilink3 = HeadUnit("sx328", 29, "eng.20250101", "BYD Atto 3")
    private val android14 = HeadUnit("DX_BYD_AUTO", 34, "eng.scm.20261015.101010", "BYD Shark 6")

    private fun experimentHeadUnit(unit: HeadUnit) =
        Sealion7HdmiProjection.isExperimentHeadUnit(unit.product, unit.sdk, unit.incremental, unit.model)

    private fun tested(unit: HeadUnit) = Sealion7HdmiProjection.matchesFirmware(unit.product, unit.sdk, unit.incremental)

    private fun config(experiment: Any?, sealion7Switch: Boolean, sealion7Model: Boolean): JSONObject {
        val projection = JSONObject().put(Sealion7HdmiProjection.CONFIG_KEY, sealion7Switch)
        if (experiment != null) projection.put(Sealion7HdmiProjection.EXPERIMENT_KEY, experiment)
        val vehicle = if (sealion7Model) JSONObject().put("modelId", "sealion7").put("modelSource", "user")
        else JSONObject().put("modelId", "seal").put("modelSource", "auto")
        return JSONObject().put("vehicle", vehicle).put("projection", projection)
    }

    private fun admitted(unit: HeadUnit, config: JSONObject, requireOptIn: Boolean = true) =
        Sealion7HdmiProjection.admissionRejection(tested(unit), experimentHeadUnit(unit), config, requireOptIn, unit.sdk == 30) == null

    @Test
    fun onlyUntestedHdmiFamilyHeadUnitsThatAreNotD50fOfferTheTestMode() {
        assertFalse(experimentHeadUnit(sealion7))
        assertFalse(experimentHeadUnit(sealion7Sept))
        assertTrue(experimentHeadUnit(shark))
        assertTrue(experimentHeadUnit(sharkOnAndroid13))
        assertFalse(experimentHeadUnit(d50f))
        assertFalse(experimentHeadUnit(d50fTrinket))
        assertFalse(experimentHeadUnit(dilink3))
        assertFalse(experimentHeadUnit(android14))
        assertFalse(Sealion7HdmiProjection.isExperimentHeadUnit(null, 30, null, null))
    }

    @Test
    fun gateTruthTable() {
        for (experiment in listOf(false, true)) {
            // Tested Sealion 7: the test mode changes nothing; the measured switch and model still decide.
            for (unit in listOf(sealion7, sealion7Sept)) {
                assertFalse(admitted(unit, config(experiment, sealion7Switch = false, sealion7Model = true)))
                assertFalse(admitted(unit, config(experiment, sealion7Switch = true, sealion7Model = false)))
                assertTrue(admitted(unit, config(experiment, sealion7Switch = true, sealion7Model = true)))
                assertTrue("switch offered", admitted(unit, config(experiment, false, true), requireOptIn = false))
            }
            // Another Android 11 build: the test mode admits it, and a picked Sealion 7 also its own switch.
            for (switch in listOf(false, true)) for (model in listOf(false, true)) {
                assertEquals(experiment || model && switch, admitted(shark, config(experiment, switch, model)))
                assertEquals("offers the Sealion 7 switch only to a picked Sealion 7", model,
                    admitted(shark, config(experiment, switch, model), false))
                // Android 12/13 stay on the test mode alone.
                assertEquals(experiment, admitted(sharkOnAndroid13, config(experiment, switch, model)))
                assertFalse(admitted(sharkOnAndroid13, config(experiment, switch, model), false))
                // D50F and non-DI5: never, with every switch on.
                for (unit in listOf(d50f, d50fTrinket, dilink3, android14)) {
                    assertFalse(admitted(unit, config(experiment, switch, model)))
                    assertFalse(admitted(unit, config(experiment, switch, model), false))
                }
            }
        }
    }

    @Test
    fun onlyBooleanTrueTurnsTheTestModeOnAndItDefaultsOff() {
        assertFalse(Sealion7HdmiProjection.isExperimentOn(null))
        assertFalse(Sealion7HdmiProjection.isExperimentOn(JSONObject()))
        for (value in listOf<Any>("true", 1, "on", JSONObject(), false)) {
            assertFalse("$value", Sealion7HdmiProjection.isExperimentOn(
                JSONObject().put(Sealion7HdmiProjection.EXPERIMENT_KEY, value)))
            // With the Sealion 7 switch off, only a Boolean true test mode admits a picked Sealion 7.
            assertFalse("$value", admitted(shark, config(value, sealion7Switch = false, sealion7Model = true)))
        }
        assertFalse(admitted(shark, config(null, sealion7Switch = false, sealion7Model = true)))
        assertTrue(Sealion7HdmiProjection.isExperimentOn(JSONObject().put(Sealion7HdmiProjection.EXPERIMENT_KEY, true)))
    }

    @Test
    fun createAdmissionHonoursTheTestModeOnlyOnAnExperimentHeadUnit() {
        val on = config(true, sealion7Switch = false, sealion7Model = false)
        val off = config(false, sealion7Switch = false, sealion7Model = false)
        assertNull(Sealion7HdmiProjection.createConfigRejection(7L, false, true) { on })
        assertEquals("untested firmware and the HDMI cluster test mode is off",
            Sealion7HdmiProjection.createConfigRejection(7L, false, true) { off })
        assertEquals("unsupported firmware",
            Sealion7HdmiProjection.createConfigRejection(7L, false, false) { error("unexpected config read") })
        // Tested firmware ignores the test mode.
        assertEquals("vehicle model is not explicitly set to Sealion 7",
            Sealion7HdmiProjection.createConfigRejection(7L, true, false) { on })
        assertEquals("durable config lock busy", Sealion7HdmiProjection.createConfigRejection(7L, false, true) { null })
    }

    @Test
    fun instrumentRestoreDoesNotDependOnAnySwitch() {
        // No config is consulted: switching the test mode off (or a restart) still restores the saved mode.
        assertTrue(Sealion7HdmiProjection.mayRestoreInstrumentMode(sealion7.product, 30, sealion7.incremental, "SL7"))
        assertTrue(Sealion7HdmiProjection.mayRestoreInstrumentMode(shark.product, 30, shark.incremental, shark.model))
        assertTrue(Sealion7HdmiProjection.mayRestoreInstrumentMode(shark.product, 33, shark.incremental, shark.model))
        for (unit in listOf(d50f, d50fTrinket, dilink3, android14)) {
            assertFalse(Sealion7HdmiProjection.mayRestoreInstrumentMode(unit.product, unit.sdk, unit.incremental, unit.model))
        }
    }

    @Test
    fun diagnosticsLogEachChangeOnceAndStaySilentUntilTheTestModeIsOn() {
        val last = AtomicReference<String?>(null)
        assertFalse(Di5HdmiExperimentDiagnostics.shouldLog(last, "off", experimentOn = false))
        assertFalse(Di5HdmiExperimentDiagnostics.shouldLog(last, "off", experimentOn = false))
        assertTrue(Di5HdmiExperimentDiagnostics.shouldLog(last, "on", experimentOn = true))
        assertFalse(Di5HdmiExperimentDiagnostics.shouldLog(last, "on", experimentOn = true))
        assertTrue(Di5HdmiExperimentDiagnostics.shouldLog(last, "off", experimentOn = false))
        assertFalse(Di5HdmiExperimentDiagnostics.shouldLog(last, "off", experimentOn = false))
        assertNotNull(last.get())
        assertEquals(listOf("moet_extension_navi_display_mode", "moet_extension_navi_focus_map"),
            Di5HdmiExperimentDiagnostics.SETTINGS)
    }

    @Test
    fun theJvmHostIsNeverAnExperimentHeadUnit() {
        // Build fields are null off-device, so every existing JVM test keeps the measured-only behaviour.
        assertFalse(Sealion7HdmiProjection.isExperimentHeadUnit())
        assertFalse(Di5HdmiExperimentDiagnostics.switchObserved(null, experimentOn = true))
    }
}
