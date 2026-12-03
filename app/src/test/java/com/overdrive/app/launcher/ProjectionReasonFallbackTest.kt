package com.overdrive.app.launcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun castFailureReasonsShownOnTheProjectionScreenAreCatalogKeys() {
        val catalog = JSONObject(File("src/main/assets/server-i18n/en.json").readText()).getJSONObject("projection")
        val cast = File("src/main/java/com/overdrive/app/launcher/ClusterCast.java").readText()
        val di5 = File("src/main/java/com/overdrive/app/launcher/DiLink5ClusterCast.kt").readText()
        val vehicle = File("src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java").readText()
        val keys = (Regex("""userReason\("([a-z0-9_]+)"""").findAll(cast) +
            Regex("""endCast\(generation, "([a-z0-9_]+)"""").findAll(cast) +
            Regex("""ProjectionFailure\(\s*"([a-z0-9_]+)"""").findAll(di5) +
            Regex("""Messages\.get\("projection\.([a-z0-9_]+)"""").findAll(vehicle))
            .map { it.groupValues[1] }.toSet()
        assertTrue(keys.containsAll(listOf("legacy_car_off", "legacy_left", "internal_state_failed")))
        val missing = keys.filterNot(catalog::has)
        assertTrue("projection keys missing from server-i18n/en.json: $missing", missing.isEmpty())
        // Legacy reasons reach the cast error toast, so none is stored as an English literal.
        assertFalse(Regex("""refuse\("|lastLegacyFailure = "[^"]|resolveOutcome\([^;]*false, "[^"]""")
            .containsMatchIn(cast))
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
