package com.overdrive.app.launcher

import com.overdrive.app.customlayouts.model.Panel
import com.overdrive.app.launcher.dilink5.cluster.DiLink5HostedProjectionBridge.AppDisplayInfo
import com.overdrive.app.launcher.dilink5.cluster.DiLink5ProjectionConfig
import com.overdrive.app.launcher.dilink5.cluster.HostedProjectionGeometry
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Sealion7HdmiProjectionTest {
    private fun assertPanel(mode: String, width: Int, height: Int, panel: Panel) {
        assertEquals(mode, panel.mode)
        assertEquals(width, panel.w)
        assertEquals(height, panel.h)
    }

    @Test
    fun onlyTheOptedInHdmiSessionUsesThe480PixelCustomLayout() {
        val hdmi = requireNotNull(Sealion7HdmiProjection.geometry(AppDisplayInfo(1, 1920, 720, 213)))
        assertPanel("band", 1920, 480,
            diLink5CustomLayoutsPanel("HDMI Screen", 1920, 720, hdmi, null, sealion7Hdmi = true))
        assertPanel("full", 1920, 720,
            diLink5CustomLayoutsPanel("HDMI Screen", 1920, 720, hdmi, null, sealion7Hdmi = false))
    }

    @Test
    fun existingDedicatedBandAndMiniMapKeepTheirOwnDimensions() {
        assertPanel("band", 1600, 400,
            diLink5CustomLayoutsPanel("cluster_1", 1600, 400, null, null, sealion7Hdmi = false))
        val miniMap = DiLink5ProjectionBounds(1088, 0, 1600, 400)
        assertPanel("full", 512, 400,
            diLink5CustomLayoutsPanel("cluster_1", 1600, 400, null, miniMap, sealion7Hdmi = false))
    }

    @Test
    fun onlyTheCapturedFirmwareAndAnExplicitSealion7SelectionQualify() {
        val product = "DX_BYD_AUTO"
        val firmware = "eng.scm.20260603.212028"
        assertTrue(Sealion7HdmiProjection.matchesFirmware(product, 30, firmware))
        assertFalse(Sealion7HdmiProjection.matchesFirmware(product, 33, firmware))
        assertFalse(Sealion7HdmiProjection.matchesFirmware("other_$product", 30, firmware))
        assertFalse(Sealion7HdmiProjection.matchesFirmware(product, 30, "$firmware.1"))
        assertFalse(Sealion7HdmiProjection.matchesFirmware(product, 30, null))
        // #1677: the 2609 build (same product, Android 11, same HDMI panel).
        assertTrue(Sealion7HdmiProjection.matchesFirmware(product, 30, "eng.scm.20260920.214554"))
        assertFalse(Sealion7HdmiProjection.matchesFirmware(product, 31, "eng.scm.20260920.214554"))

        assertTrue(Sealion7HdmiProjection.isUserSelected("sealion7", "user"))
        for (source in listOf(null, "unset", "auto", "legacy", true)) {
            assertFalse(Sealion7HdmiProjection.isUserSelected("sealion7", source))
        }
        assertFalse(Sealion7HdmiProjection.isUserSelected("seal", "user"))
        assertFalse(Sealion7HdmiProjection.isUserSelected(null, "user"))
    }

    @Test
    fun nothingGoesStraightToAnInstrumentOlderThanJune2026() {
        // #1426: on the April build such messages left the car's own map in the middle band, through Android's restarts.
        for (older in listOf("eng.scm.20260413.234037", "eng.scm.20251101.121650", "eng.scm.20260602.235959")) {
            assertFalse(older, Sealion7HdmiProjection.takesStraightMessages(older))
        }
        for (newer in listOf("eng.scm.20260603.212028", "eng.scm.20260722.101500", "eng.scm.20260920.214554", "eng.scm.20270105.090000")) {
            assertTrue(newer, Sealion7HdmiProjection.takesStraightMessages(newer))
        }
        // A build that does not say when it was made could be an older one.
        for (unknown in listOf(null, "", "eng.20270101", "eng.scm.2026", "eng.scm.99999999", "V14.20270101.1", "x eng.scm.20270105.090000")) {
            assertFalse("$unknown", Sealion7HdmiProjection.takesStraightMessages(unknown))
        }
        assertFalse("off the car", Sealion7HdmiProjection.takesStraightMessages())
    }

    @Test
    fun existingConfigurationDefaultsOffAndOnlyBooleanTrueOptsIn() {
        val key = Sealion7HdmiProjection.CONFIG_KEY
        val projection = JSONObject()
        assertFalse(Sealion7HdmiProjection.isOptedIn(null))
        assertFalse(Sealion7HdmiProjection.isOptedIn(projection))
        DiLink5ProjectionConfig.applyDefaults(projection)
        assertFalse(projection.getBoolean(key))

        assertFalse(Sealion7HdmiProjection.isOptedIn(projection.put(key, "true")))
        assertFalse(Sealion7HdmiProjection.isOptedIn(projection.put(key, 1)))
        projection.put(key, true)
        DiLink5ProjectionConfig.applyDefaults(projection)
        assertTrue(Sealion7HdmiProjection.isOptedIn(projection))
    }

    @Test
    fun ignitionEligibilityUsesTheExplicitVehicleAndSwitchWithoutAConnectedPanel() {
        val selection = JSONObject().put("modelId", "sealion7").put("modelSource", "user")
        val projection = JSONObject()
        val config = JSONObject().put("vehicle", selection).put("projection", projection)
        assertFalse(Sealion7HdmiProjection.matchesVehicleConfig(config, true))
        projection.put(Sealion7HdmiProjection.CONFIG_KEY, true)
        assertTrue(Sealion7HdmiProjection.matchesVehicleConfig(config, true))
        selection.put("modelSource", "auto")
        assertFalse(Sealion7HdmiProjection.matchesVehicleConfig(config, true))
        selection.put("modelSource", "user").put("modelId", "seal")
        assertFalse(Sealion7HdmiProjection.matchesVehicleConfig(config, true))
    }

    @Test
    fun createReportsTheActualAdmissionFailureAndUsesTheRequestDeadline() {
        val selection = JSONObject().put("modelId", "sealion7").put("modelSource", "user")
        val projection = JSONObject().put(Sealion7HdmiProjection.CONFIG_KEY, true)
        val config = JSONObject().put("vehicle", selection).put("projection", projection)
        val deadline = 3123L
        fun rejection() = Sealion7HdmiProjection.createConfigRejection(deadline, true) {
            assertEquals(deadline, it)
            config
        }
        assertNull(rejection())
        projection.put(Sealion7HdmiProjection.CONFIG_KEY, false)
        assertEquals("Full HDMI opt-in is disabled", rejection())
        selection.put("modelSource", "auto")
        assertEquals("vehicle model is not explicitly set to Sealion 7", rejection())
        assertEquals("durable config lock busy", Sealion7HdmiProjection.createConfigRejection(deadline, true) { null })
        assertEquals("durable config unavailable (IllegalStateException)",
            Sealion7HdmiProjection.createConfigRejection(deadline, true) { error("unreadable") })
        assertEquals("unsupported firmware",
            Sealion7HdmiProjection.createConfigRejection(deadline, false) { error("unexpected config read") })
    }

    @Test
    fun fullWindowAndContentBufferMatchThePanelWithoutAnApprovedMapRectangle() {
        val display = AppDisplayInfo(2, 1920, 720, 160)
        val expected = HostedProjectionGeometry(
            1920, 720, 160, HostedProjectionGeometry.Bounds(0, 0, 1920, 720), 1920, 720,
        )
        assertEquals(expected, Sealion7HdmiProjection.geometry(display))
        assertNull(Sealion7HdmiProjection.geometry(display.copy(displayId = 0)))
        assertNull(Sealion7HdmiProjection.geometry(display.copy(width = 1919)))
        assertNull(Sealion7HdmiProjection.geometry(display.copy(height = 1080)))
        assertNull(Sealion7HdmiProjection.geometry(display.copy(densityDpi = 0)))

        assertTrue(Sealion7HdmiProjection.matchesGeometry(0, 0, 1920, 720, 1920, 720))
        assertFalse(Sealion7HdmiProjection.matchesGeometry(1, 0, 1920, 720, 1920, 720))
        assertFalse(Sealion7HdmiProjection.matchesGeometry(0, 1, 1920, 720, 1920, 720))
        assertFalse(Sealion7HdmiProjection.matchesGeometry(0, 0, 1919, 720, 1920, 720))
        assertFalse(Sealion7HdmiProjection.matchesGeometry(0, 0, 1920, 720, 960, 360))
    }
}
