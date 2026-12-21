package com.overdrive.app.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DebugControlsTest {
    private val resources = File("src/main/res")

    @Test fun bothOrientationsHaveAnInactiveCardAndNeverRestoreTheSwitch() {
        for (page in listOf("fragment_settings", "fragment_settings_privacy")) {
            val xml = File(resources, "layout/$page.xml").readText()
            assertTrue(page, xml.substringBefore("@layout/card_debug_capture").substringAfterLast('<').startsWith("ViewStub"))
        }
        val card = File(resources, "layout/card_debug_capture.xml").readText()
        val toggle = card.substringAfter("@+id/debugModeSwitch").substringBefore("/>")
        assertTrue(toggle.contains("android:saveEnabled=\"false\""))
        assertFalse(toggle.contains("android:checked=\"true\""))
    }

    @Test fun eachCaptureLevelHasItsOwnTranslationKey() {
        val strings = File(resources, "values/strings.xml").readText()
        for (level in listOf("standard", "detailed", "exhaustive")) {
            assertTrue(level, strings.contains("<string name=\"debug_capture_$level\">"))
        }
        assertFalse(strings.contains("<string-array name=\"debug_capture"))
    }
}
