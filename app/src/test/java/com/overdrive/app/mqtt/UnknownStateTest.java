package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.BydVehicleData;

import org.json.JSONObject;
import org.junit.Test;

public class UnknownStateTest {

    @Test
    public void aMissingPm25ReadingClearsTheRetainedPeakButDoesNotAddAnOutsideSensor() throws Exception {
        TelemetryDiffer differ = new TelemetryDiffer();
        JSONObject peak = new JSONObject();
        MqttConnectionManager.putPm25(peak, null, "pm25_inside", 309);
        MqttConnectionManager.putPm25(peak, null, "pm25_outside", BydVehicleData.UNAVAILABLE);
        assertFalse(peak.has("pm25_outside"));
        differ.markKeysSent(peak, differ.changedKeys(peak), 1_000L);

        JSONObject missing = new JSONObject();
        MqttConnectionManager.putPm25(missing, peak, "pm25_inside", BydVehicleData.UNAVAILABLE);
        MqttConnectionManager.putPm25(missing, peak, "pm25_outside", 65535);
        assertFalse(missing.has("pm25_outside"));
        assertTrue(differ.changedKeys(missing).contains("pm25_inside"));
        assertEquals("None", HomeAssistantDiscovery.statePayload(missing.get("pm25_inside")));
        differ.markKeysSent(missing, differ.changedKeys(missing), 16_000L);

        JSONObject stillMissing = new JSONObject();
        MqttConnectionManager.putPm25(stillMissing, missing, "pm25_inside", -1);
        assertEquals(JSONObject.NULL, stillMissing.get("pm25_inside"));
        assertTrue(differ.changedKeys(stillMissing).isEmpty());
        JSONObject recovered = new JSONObject();
        MqttConnectionManager.putPm25(recovered, stillMissing, "pm25_inside", 0);
        assertTrue(differ.changedKeys(recovered).contains("pm25_inside"));
        assertEquals(0, recovered.getInt("pm25_inside"));
    }

    @Test
    public void bothPm25ChannelsUseTheCollectorsRange() throws Exception {
        JSONObject sample = new JSONObject();
        MqttConnectionManager.putPm25(sample, null, "pm25_inside", 1001);
        MqttConnectionManager.putPm25(sample, null, "pm25_outside", 3000);
        assertEquals(1001, sample.getInt("pm25_inside"));
        assertEquals(3000, sample.getInt("pm25_outside"));
        JSONObject next = new JSONObject();
        MqttConnectionManager.putPm25(next, sample, "pm25_inside", 11);
        MqttConnectionManager.putPm25(next, sample, "pm25_outside", 3001);
        assertEquals(11, next.getInt("pm25_inside"));
        assertEquals(JSONObject.NULL, next.get("pm25_outside"));
    }

    @Test
    public void anUnknownValueIsSentAsNoneBecauseHomeAssistantIgnoresAnEmptyOne() {
        assertEquals("None", HomeAssistantDiscovery.statePayload(JSONObject.NULL));
        assertEquals("0", HomeAssistantDiscovery.statePayload(0));
        assertEquals("sport", HomeAssistantDiscovery.statePayload("sport"));
    }

    @Test
    public void chargingTimeLeftIsOneNumberInMinutes() throws Exception {
        JSONObject payload = new JSONObject();
        MqttConnectionManager.putChargingTimeLeft(payload, 18, 1);
        assertEquals(1081, payload.get("charging_time_left"));
        assertEquals(18, payload.get("charging_eta_hours"));
        assertEquals(1, payload.get("charging_eta_minutes"));
    }

    @Test
    public void chargingTimeLeftIsClearedWhenTheCarStopsReportingIt() throws Exception {
        JSONObject payload = new JSONObject();
        MqttConnectionManager.putChargingTimeLeft(
                payload, BydVehicleData.UNAVAILABLE, BydVehicleData.UNAVAILABLE);
        assertEquals(JSONObject.NULL, payload.get("charging_time_left"));
        assertEquals(JSONObject.NULL, payload.get("charging_eta_hours"));
        assertEquals(JSONObject.NULL, payload.get("charging_eta_minutes"));
    }

    @Test
    public void chargingProgressIsClearedWhenTheCarStopsReportingIt() throws Exception {
        JSONObject payload = new JSONObject();
        MqttConnectionManager.putChargingPercent(payload, 99);
        assertEquals(99, payload.get("charging_pct"));
        MqttConnectionManager.putChargingPercent(payload, BydVehicleData.UNAVAILABLE);
        assertEquals(JSONObject.NULL, payload.get("charging_pct"));
    }
}
