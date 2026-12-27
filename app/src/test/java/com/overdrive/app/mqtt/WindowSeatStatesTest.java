package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

public class WindowSeatStatesTest {

    /** Front left, front right, rear left, rear right, sunroof, sunshade. */
    private static JSONObject windows(Integer... open) throws Exception {
        return MqttPublisherService.withArraySlots(
                new JSONObject().put("window_open", new JSONArray(Arrays.asList(open))));
    }

    @Test
    public void theWindowsControlFollowsTheFourSideWindows() throws Exception {
        assertEquals(0, windows(0, 0, 0, 0, 80, 100).get("windows_position"));
        assertEquals(15, windows(15, 15, 15, 15, 0, 0).get("windows_position"));
        assertEquals(1, windows(1, 0, 0, 0, 0, 0).get("windows_position"));
        assertEquals(99, windows(100, 100, 100, 99, 0, 0).get("windows_position"));
        assertEquals(100, windows(100, 100, 100, 100, 0, 0).get("windows_position"));
    }

    @Test
    public void anUnreadSideWindowIsNotReportedAsClosed() throws Exception {
        assertFalse(windows(0, 0, -1, 0, 0, 0).has("windows_position"));
    }

    @Test
    public void anOpenSunshadeIsNotAnOpenWindow() throws Exception {
        assertEquals(0, windows(0, 0, 0, 0, 0, 100).get("window_open_any"));
        assertEquals(1, windows(0, 0, 0, 0, 20, 0).get("window_open_any"));
    }

    @Test
    public void coversReportWhereTheyAreButTakeNoPosition() {
        for (String key : new String[]{"windows_all", "sunroof", "sunshade"}) {
            VehicleControlCatalog.ControlEntity cover = VehicleControlCatalog.get(key);
            JSONObject c = cover.component("base", "node");
            assertEquals("base/" + cover.stateKey, c.optString("position_topic"));
            assertFalse(key, c.has("set_position_topic"));
            assertFalse(key, c.has("optimistic"));
        }
    }

    @Test
    public void seatControlsShowTheLevelTheCarReports() throws Exception {
        JSONObject out = MqttPublisherService.withArraySlots(new JSONObject()
                .put("seat_heat", new JSONArray(Arrays.asList(0, 2)))
                .put("seat_cool", new JSONArray(Arrays.asList(1, 3))));
        assertEquals("off", out.get("seat_heat_driver"));
        assertEquals("high", out.get("seat_heat_passenger"));
        assertEquals("low", out.get("seat_vent_driver"));
        assertEquals("high", out.get("seat_vent_passenger"));
        assertEquals(3, out.get("seat_cool_level_passenger"));
        assertFalse(TelemetryFieldCatalog.isDiscoverable("seat_heat_driver"));
    }
}
