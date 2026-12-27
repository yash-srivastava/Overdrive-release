package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

public class ControlStateTopicsTest {

    /** A state key no control reads would be published for nobody. */
    @Test
    public void everyControlStateKeyHasAControlAndNoSensor() {
        Set<String> read = new HashSet<>();
        for (VehicleControlCatalog.ControlEntity e : VehicleControlCatalog.all()) read.add(e.stateKey);
        for (String key : TelemetryFieldCatalog.CONTROL_STATE_KEYS) {
            assertTrue(key, read.contains(key));
            assertTrue(key, TelemetryFieldCatalog.isPublishable(key));
            assertFalse(key, TelemetryFieldCatalog.isDiscoverable(key));
        }
    }

    @Test
    public void aSwitchReportsItsStateInsteadOfAssumingIt() {
        JSONObject c = VehicleControlCatalog.get("adas_aeb").component("car", "node");
        assertNotNull(c);
        assertEquals("car/adas_aeb", c.optString("state_topic"));
        assertFalse(c.has("optimistic"));
    }

    @Test
    public void aSelectEchoesTheOptionItWasSetTo() {
        assertEcho("lane_assist", "3", "3");
        assertEcho("regen_level", "high", "high");
        assertEcho("steering_mode", "comfort", "comfort");
        assertEcho("brake_feel", "sport", "sport");
    }

    private static void assertEcho(String control, String payload, String state) {
        VehicleControlCatalog.ControlEntity e = VehicleControlCatalog.get(control);
        VehicleControlCatalog.ControlAction action = e.toAction(null, payload, null);
        assertEquals(e.stateKey, action.echoKey);
        assertEquals(state, action.echoValue);
    }
}
