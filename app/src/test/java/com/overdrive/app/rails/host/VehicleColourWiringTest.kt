package com.overdrive.app.rails.host

import com.overdrive.app.server.ModelsApiHandler
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owner's paint, interior colour and model reach the car pictures within seconds, and show the same car. */
class VehicleColourWiringTest {

    @Test
    fun aVehicleSaveInTheDaemonIsReadOnTheReadersNextPass() {
        // the vehicle page's POST /api/models/selected writes the "vehicle" section; a restore or migration saves "all"
        assertTrue(DaemonVehicleSource.configWatches("vehicle"))
        assertTrue(DaemonVehicleSource.configWatches("all"))
        assertTrue(DaemonVehicleSource.configWatches("tyres"))
        assertFalse(DaemonVehicleSource.configWatches("camera"))
        assertFalse(DaemonVehicleSource.configWatches("recording"))
        // asked: read now, however recently the settings were read
        val now = 1_000_000L
        assertTrue(DaemonVehicleSource.configDue(true, now, now - 1))
        assertFalse(DaemonVehicleSource.configDue(false, now, now - 1))
    }

    @Test
    fun aWriteInAnotherProcessIsReadWithinSeconds() {
        val now = 1_000_000L
        assertTrue("at most 5 s, not 30", DaemonVehicleSource.CONFIG_MS <= 5_000L)
        assertTrue(DaemonVehicleSource.configDue(false, now, now - DaemonVehicleSource.CONFIG_MS))
        assertFalse(DaemonVehicleSource.configDue(false, now, now - DaemonVehicleSource.CONFIG_MS + 1))
        assertTrue("never read yet", DaemonVehicleSource.configDue(false, now, 0L))
    }

    @Test
    fun anUnconfirmedModelShowsTheConfigsOwnCarEverywhere() {
        val manifest = JSONObject().put("default", "seal").put("models", JSONArray()
            .put(JSONObject().put("id", "seal"))
            .put(JSONObject().put("id", "sealion7")))
        // DiLink 5 writes the Sealion 7 unconfirmed: the web page and cluster draw it, as the launcher does
        assertEquals("sealion7", ModelsApiHandler.displayFallback("sealion7", manifest, "seal"))
        assertEquals("seal", ModelsApiHandler.displayFallback("seal", manifest, "seal"))
        // a model the manifest no longer has, or none: the manifest's default
        assertEquals("seal", ModelsApiHandler.displayFallback("gone", manifest, "seal"))
        assertEquals("seal", ModelsApiHandler.displayFallback("", manifest, "seal"))
        assertEquals("seal", ModelsApiHandler.displayFallback(null, manifest, "seal"))
    }
}
