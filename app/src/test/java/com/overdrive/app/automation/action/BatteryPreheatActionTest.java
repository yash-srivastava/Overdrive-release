package com.overdrive.app.automation.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import com.overdrive.app.automation.AutomationAction;

import org.json.JSONObject;
import org.junit.Test;

public class BatteryPreheatActionTest {
    @Test
    public void startSendsEnabledTrueToTheBatteryHeatEndpoint() throws Exception {
        assertEquals(true, body("batteryPreheat").get("enabled"));
    }

    @Test
    public void stopSendsEnabledFalseToTheBatteryHeatEndpoint() throws Exception {
        assertEquals(false, body("batteryPreheatStop").get("enabled"));
    }

    private static JSONObject body(String id) throws Exception {
        ApiAction action = (ApiAction) new Actions().getAction(id);
        AutomationAction parsed = action.fromJson(new JSONObject().put("type", id)
                .put("variables", new JSONObject()));
        assertNotNull(id, parsed);
        String[] request = action.requestOf(parsed);
        assertNotNull(id, request);
        assertEquals("POST", action.method());
        assertEquals("/api/vehicle/battery-heat", request[0]);
        return new JSONObject(request[1]);
    }
}
