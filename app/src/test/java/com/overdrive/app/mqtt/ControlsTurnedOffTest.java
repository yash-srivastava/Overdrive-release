package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class ControlsTurnedOffTest {

    private static JSONObject components(boolean controls) throws Exception {
        return new JSONObject(HomeAssistantDiscovery.buildBundle("test", null, null, null, "car",
                new JSONObject().put("soc", 67), null, controls)).getJSONObject("cmps");
    }

    @Test
    public void everyControlIsRemovedWhenControlIsOff() throws Exception {
        JSONObject cmps = components(false);
        for (VehicleControlCatalog.ControlEntity ent : VehicleControlCatalog.all()) {
            JSONObject c = cmps.getJSONObject("ctl_" + ent.key);
            assertEquals(ent.key, 1, c.length());
            assertEquals(ent.key, ent.platform, c.getString("p"));
        }
        assertTrue("sensors stay", cmps.getJSONObject("soc").has("state_topic"));
    }
}
