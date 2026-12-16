package com.overdrive.app.rails.host

import com.overdrive.app.monitor.ChargingTypeClassifier
import com.overdrive.app.overlay.GlassWidgetsFeed
import com.overdrive.rails.VehicleSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The charger's kind (DC or AC) reaches the launcher's rails and the widgets overlay by the guarded verdict ABRP, MQTT
 * and session pricing use: a misread DC gun no longer shows an AC charge as DC, and the overlay's charging card gets
 * its DC look (it always had "unknown").
 */
class ChargerKindTest {
    private val unknown = ChargingTypeClassifier.UNKNOWN

    @Test
    fun theRailsSnapshotCarriesTheGuardedVerdict() {
        // the gun's own word, backed by the power
        assertEquals(VehicleSnapshot.NO, DaemonVehicleSource.chargeDcOf(2, 7.2f, true, unknown))
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.chargeDcOf(3, 120f, true, unknown))
        // a DC gun read on an AC charge: not proved (it was DC)
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.chargeDcOf(3, 7f, true, unknown))
        // a combo or unread gun: DC once no AC charger could reach the power
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.chargeDcOf(4, 60f, true, unknown))
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.chargeDcOf(4, 11f, true, unknown))
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.chargeDcOf(-1, 60f, true, unknown))
        // a proved DC session stays DC through its taper; an unmeasured power is no evidence
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.chargeDcOf(3, 8f, true, ChargingTypeClassifier.DC))
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.chargeDcOf(3, Float.NaN, true, unknown))
        // plugged in, not charging: only an AC gun is proof
        assertEquals(VehicleSnapshot.NO, DaemonVehicleSource.chargeDcOf(2, Float.NaN, false, unknown))
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.chargeDcOf(3, Float.NaN, false, unknown))
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.chargeDcOf(1, Float.NaN, false, unknown))
    }

    @Test
    fun theOverlaysChargingCardReadsTheVerdictFromTheSummary() {
        fun dc(charging: JSONObject) = GlassWidgetsFeed.parse(JSONObject().put("charging", charging.put("active", true))).chargingState.dc
        assertEquals(true, dc(JSONObject().put("kw", 142.0).put("dc", true)))
        assertEquals(false, dc(JSONObject().put("kw", 7.0).put("dc", false)))
        assertNull("not proved yet", dc(JSONObject().put("kw", 7.0).put("dc", JSONObject.NULL)))
        assertNull("a core without it", dc(JSONObject().put("kw", 7.0)))
    }
}
