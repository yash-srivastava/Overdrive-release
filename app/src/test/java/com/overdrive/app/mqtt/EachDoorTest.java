package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class EachDoorTest {

    private final boolean[] seen = new boolean[6];

    private JSONObject doors(int... states) throws Exception {
        JSONObject payload = new JSONObject();
        MqttConnectionManager.putDoors(payload, states, seen);
        return payload;
    }

    @Test
    public void eachDoorHasItsOwnState() throws Exception {
        JSONObject p = doors(0, 1, 0, 0, 0, 1, -1);
        assertEquals(0, p.get("door_open_lf"));
        assertEquals(1, p.get("door_open_rf"));
        assertEquals(0, p.get("hood_open"));
        assertEquals(1, p.get("trunk_open"));
        assertEquals(6, p.length());
    }

    @Test
    public void aDoorThatNeverReportsIsLeftOut() throws Exception {
        assertEquals(5, doors(0, 0, 0, 0, -1, 0).length());
        assertEquals(0, new EachDoorTest().doors().length());
    }

    @Test
    public void aDoorThatStopsReportingBecomesUnknownNotClosed() throws Exception {
        doors(0, 0, 0, 0, 0, 0);
        assertEquals(JSONObject.NULL, doors(-1, 0, 0, 0, 0, 0).get("door_open_lf"));
        JSONObject failedRead = new JSONObject();
        MqttConnectionManager.putDoors(failedRead, null, seen);
        assertEquals(JSONObject.NULL, failedRead.get("trunk_open"));
    }

    @Test
    public void everyDoorIsADoorSensor() throws Exception {
        for (String key : new String[]{"door_open_lf", "door_open_rr", "hood_open", "trunk_open"}) {
            assertTrue(TelemetryFieldCatalog.get(key).isBinary());
            assertEquals("door", TelemetryFieldCatalog.get(key).deviceClass);
        }
    }
}
