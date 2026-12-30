package com.overdrive.app.config

import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBackupSupportSettingsTest {
    @Test
    fun fullyPopulatedConfigKeepsOnlyAllowlistedPrimitivesAndKnownEnums() {
        val live = JSONObject()
            .put("surveillance", JSONObject()
                .put("surveillanceEnabled", true)
                .put("armMode", "lock")
                .put("accOffMode", "future-mode")
                .put("operatingMode", "")
                .put("sensitivity", 0.04)
                .put("freeFormNote", "private note")
                .put("futureKey", "future private value"))
            .put("camera", JSONObject()
                .put("cameraMode", "dilink5")
                .put("cameraName", "My car")
                .put("targetFps", 15))
            .put("recording", JSONObject()
                .put("recordingQuality", "MAX")
                .put("codec", "H265")
                .put("quality", "future-quality")
                .put("userLabel", "private label"))
            .put("logging", JSONObject()
                .put("minLevel", "INFO")
                .put("freeText", "private log label"))
            .put("tripAnalytics", JSONObject()
                .put("enabled", true)
                .put("installLabel", "private analytics label"))
            .put("safeKeep", JSONObject()
                .put("enabled", true)
                .put("destinations", JSONArray().put(JSONObject()
                    .put("params", JSONObject()
                        .put("bucket", "private bucket")
                        .put("share", "private share")
                        .put("prefix", "private prefix")
                        .put("domain", "private.example.invalid")
                        .put("region", "private region")
                        .put("certSha256", "private certificate")
                        .put("relinkId", "private relink id"))
                    .put("encryption", JSONObject().put("recipients", JSONArray().put("private recipient")))))
                .put("limits", JSONObject().put("homeSsids", JSONArray().put("Home Wi-Fi")))
                .put("notify", JSONObject().put("needsAuth", true)
                    .put("quota", true).put("mobileCap", false).put("evidenceSaved", true)))
            .put("analytics", JSONObject()
                .put("installId", "private-install-id")
                .put("installIdMintedMs", 123456L))
            .put("roadSense", JSONObject()
                .put("enabled", true)
                .put("warnMode", "visual")
                .put("warnLeadSeconds", 2026.1229)
                .put("warnFloorMeters", 75.01234)
                .put("calVehicleKey", "synthetic-calibration-key")
                .put("syncWorkerUrl", "https://private.example.invalid"))
            .put("mqtt", JSONObject().put("enabled", true).put("brokerUrl", "tcp://private.example.invalid"))
            .put("futureSection", JSONObject().put("freeText", "future private value"))

        val snapshot = ConfigBackupService.buildSupportSettingsSnapshot("1.0", "Test model", 123L, live)
        val exported = snapshot.getJSONObject("settings").getJSONObject("unified")
        val omitted = snapshot.getJSONArray("omitted")
        val json = snapshot.toString()

        assertTrue(exported.getJSONObject("surveillance").getBoolean("surveillanceEnabled"))
        assertEquals("lock", exported.getJSONObject("surveillance").getString("armMode"))
        assertEquals("<set>", exported.getJSONObject("surveillance").getString("accOffMode"))
        assertEquals("<unset>", exported.getJSONObject("surveillance").getString("operatingMode"))
        assertEquals("dilink5", exported.getJSONObject("camera").getString("cameraMode"))
        assertEquals("MAX", exported.getJSONObject("recording").getString("recordingQuality"))
        assertEquals("H265", exported.getJSONObject("recording").getString("codec"))
        assertEquals("<set>", exported.getJSONObject("recording").getString("quality"))
        assertEquals("INFO", exported.getJSONObject("logging").getString("minLevel"))
        assertTrue(exported.getJSONObject("tripAnalytics").getBoolean("enabled"))
        assertTrue(exported.getJSONObject("safeKeep").getBoolean("enabled"))
        assertTrue(exported.getJSONObject("safeKeep").getJSONObject("notify").getBoolean("needsAuth"))
        assertTrue(exported.getJSONObject("roadSense").getBoolean("enabled"))
        assertEquals("visual", exported.getJSONObject("roadSense").getString("warnMode"))
        assertEquals(2026.1229, exported.getJSONObject("roadSense").getDouble("warnLeadSeconds"), 0.000001)
        assertEquals(75.01234, exported.getJSONObject("roadSense").getDouble("warnFloorMeters"), 0.000001)

        assertFalse(exported.has("analytics"))
        assertFalse(exported.has("mqtt"))
        assertFalse(exported.has("futureSection"))
        assertFalse(json.contains("private-install-id"))
        assertFalse(json.contains("Home Wi-Fi"))
        assertFalse(json.contains("private bucket"))
        assertFalse(json.contains("private share"))
        assertFalse(json.contains("private prefix"))
        assertFalse(json.contains("private.example.invalid"))
        assertFalse(json.contains("private region"))
        assertFalse(json.contains("private certificate"))
        assertFalse(json.contains("private relink id"))
        assertFalse(json.contains("private recipient"))
        assertFalse(json.contains("synthetic-calibration-key"))
        assertFalse(json.contains("private note"))
        assertFalse(json.contains("future private value"))

        val omittedPaths = (0 until omitted.length()).map { omitted.getString(it) }.toSet()
        assertTrue("analytics.installId" in omittedPaths)
        assertTrue("roadSense.calVehicleKey" in omittedPaths)
        assertTrue("safeKeep.limits.homeSsids" in omittedPaths)
        assertTrue("safeKeep.destinations.params.bucket" in omittedPaths)
        assertTrue("safeKeep.destinations.params.share" in omittedPaths)
        assertTrue("safeKeep.destinations.encryption.recipients" in omittedPaths)
        assertTrue("surveillance.[other]" in omittedPaths)
        assertTrue("futureSection.[other]" in omittedPaths)

        val survivingStrings = mutableListOf<String>()
        collectStrings(exported, survivingStrings)
        assertTrue(survivingStrings.all {
            it in setOf("lock", "<set>", "<unset>", "dilink5", "MAX", "H265", "INFO", "visual")
        })
        assertTrue(live.getJSONObject("analytics").has("installId"))
        assertTrue(live.getJSONObject("safeKeep").getJSONObject("limits").has("homeSsids"))
    }

    @Test
    fun dropsAnOversizedValueWithoutDiscardingItsSectionOrSnapshot() {
        val live = JSONObject().put("surveillance", JSONObject()
            .put("surveillanceEnabled", true)
            .put("minObjectSize", BigDecimal("0." + "1".repeat(20_000))))

        val snapshot = ConfigBackupService.buildSupportSettingsSnapshot("1.0", "Test model", 123L, live)
        val exported = snapshot.getJSONObject("settings").getJSONObject("unified")
        val omitted = snapshot.getJSONArray("omitted")

        assertTrue(exported.getJSONObject("surveillance").getBoolean("surveillanceEnabled"))
        assertFalse(exported.getJSONObject("surveillance").has("minObjectSize"))
        assertTrue((0 until omitted.length()).map { omitted.getString(it) }
            .contains("surveillance.minObjectSize"))
    }

    private fun collectStrings(value: Any?, result: MutableList<String>) {
        when (value) {
            is String -> result.add(value)
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) collectStrings(value.opt(keys.next()), result)
            }
            is JSONArray -> for (i in 0 until value.length()) collectStrings(value.opt(i), result)
        }
    }
}
