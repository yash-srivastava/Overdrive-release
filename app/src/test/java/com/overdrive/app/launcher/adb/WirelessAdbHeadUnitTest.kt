package com.overdrive.app.launcher.adb

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The wireless ADB restore on the 2026 Seal's head unit, which runs in the default mode (#2715). */
class WirelessAdbHeadUnitTest {
    private val modes = listOf("default", "dilink4", "dilink5", "camera2", "surface_texture", null)

    @Test fun theSealRestoresInEveryModeAndOtherCarsOnlyInDiLink5Mode() {
        for (mode in modes) {
            assertTrue("$mode", WirelessAdbHeadUnit.appliesIn(mode, d50f = true))
            assertEquals("$mode", mode == "dilink5", WirelessAdbHeadUnit.appliesIn(mode, d50f = false))
        }
    }

    @Test fun theSealIsNeverSwitchedOnByDefaultAndAnOffSurvivesAChangeToDiLink5Mode() {
        var section = JSONObject().put("automaticRestore", false)
        fun store(diLink5: Boolean, wireless: Boolean) = DiLink5AdbRecoveryStateStore(
            readSection = { JSONObject(section.toString()) },
            writeSection = { patch ->
                val next = JSONObject(section.toString())
                patch.keys().forEach { next.put(it, patch.get(it)) }
                section = next
                true
            },
            diLink5 = { diLink5 },
            marksChoice = { wireless },
        )
        assertFalse(store(diLink5 = false, wireless = true).load().automaticRestore)
        assertTrue("DiLink 5 mode is on by default", store(diLink5 = true, wireless = true).load().automaticRestore)

        assertTrue(store(diLink5 = false, wireless = true).setAutomaticRestore(true))
        val on = store(diLink5 = false, wireless = true).load()
        assertTrue(on.automaticRestore)
        assertFalse("an owner's choice", on.automaticRestoreByDefault)

        assertTrue(store(diLink5 = false, wireless = true).setAutomaticRestore(false))
        assertFalse(store(diLink5 = false, wireless = true).load().automaticRestore)
        assertFalse(store(diLink5 = true, wireless = true).load().automaticRestore)
    }

    @Test fun otherCarsStoreTheSwitchAsBefore() {
        val written = mutableListOf<JSONObject>()
        val store = DiLink5AdbRecoveryStateStore(
            readSection = { JSONObject() },
            writeSection = { written.add(it) },
            diLink5 = { false },
            marksChoice = { false },
        )
        assertTrue(store.setAutomaticRestore(true))
        assertEquals("""{"automaticRestore":true}""", written.single().toString())
    }

    @Test fun bydsOwnAdbServicesStayInDiLink5Mode() {
        val adb = "src/main/java/com/overdrive/app/launcher"
        val fallback = File("$adb/adb/DiLink5ClassicAdbFallback.kt").readText()
        assertTrue(fallback.contains("if (finished || !DiLink5Platform.isSelected()) return"))
        for (file in listOf("DiLink5AdbRecoveryEscalator.kt", "adb/DiLink5ClassicAdbFallback.kt", "adb/DiLink5ClassicAdbRestart.kt")) {
            assertFalse(file, File("$adb/$file").readText().contains("WirelessAdbHeadUnit"))
        }
    }
}
