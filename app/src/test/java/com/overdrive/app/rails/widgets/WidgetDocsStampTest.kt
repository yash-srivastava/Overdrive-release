package com.overdrive.app.rails.widgets

import com.overdrive.app.server.LocaleManager
import org.junit.Assert.assertEquals
import org.junit.Test

/** The ready-made widgets' updatedMs the launcher sees: it moves with the app's language, so their words are fetched again. */
class WidgetDocsStampTest {
    private val fileMs = 1_764_870_000_000L

    @Test
    fun englishKeepsTheFilesTime() {
        assertEquals(fileMs, WidgetsHost.WidgetDocs.bundledStamp(fileMs, "en"))
    }

    @Test
    fun eachLanguageHasItsOwnStampForTheSameFile() {
        val stamps = LocaleManager.SUPPORTED.map { WidgetsHost.WidgetDocs.bundledStamp(fileMs, it) }
        assertEquals(LocaleManager.SUPPORTED.size, stamps.toSet().size)
    }
}
