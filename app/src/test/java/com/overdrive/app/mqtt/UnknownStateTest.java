package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.byd.BydVehicleData;

import org.json.JSONObject;
import org.junit.Test;

public class UnknownStateTest {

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
