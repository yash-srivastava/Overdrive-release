package com.overdrive.app.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProjectionReasonFallbackTest {
    @Test
    fun aKeyMissingFromAnOlderCatalogReadsAsWordsNotARawKey() {
        assertEquals("test only missing reason", projectionReason("test_only_missing_reason"))
    }

    @Test
    fun aWrappedReasonSurvivesAMissingKeySoOemTakeoverIsStillDetected() {
        val oem = "OEM projection service repeatedly reclaimed display 3"
        val wrapped = projectionReason("test_only_missing_suffix", oem)
        assertEquals("$oem; test only missing", wrapped)
        assertTrue(wrapped.contains("reclaimed display"))
    }

    @Test
    fun freshlyExtractedServerCatalogsReplaceTheOnesCachedDuringBootRecovery() {
        val server = File("src/main/java/com/overdrive/app/server/HttpServer.java").readText()
        val extract = server.substringAfter("public static synchronized void extractWebAssets(")
            .substringBefore("/** Hash APK metadata")
        val invalidate = extract.indexOf("Messages.invalidate();")
        assertTrue("extractWebAssets must drop cached catalogs after a fresh extraction", invalidate >= 0)
        assertTrue(invalidate > extract.indexOf("extractAssetDir(assetManager, \"server-i18n\""))
    }
}
