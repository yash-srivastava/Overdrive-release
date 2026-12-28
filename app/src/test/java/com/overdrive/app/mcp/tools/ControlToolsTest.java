package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mqtt.VehicleControlCatalog;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The control tool set: names, scope, schemas, annotations and the model-facing text. */
public class ControlToolsTest {

    private static final List<String> NAMES = Arrays.asList("set_climate", "set_charge_limit",
            "set_seat_heating", "set_seat_ventilation", "set_steering_wheel_heating", "set_sentry",
            "run_automation", "lock_car");

    @Test
    public void exactlyTheContractToolsAllInTheControlScopeAndBucket() throws Exception {
        List<String> names = new ArrayList<>();
        for (McpTool t : ControlTools.all()) {
            names.add(t.name());
            assertTrue(t.name(), t.name().matches("^[a-z][a-z0-9_]{2,47}$"));
            assertEquals(t.name(), McpScope.CONTROL, t.scope());
            assertEquals(t.name(), "control", t.rateBucket());
            assertFalse(t.name(), t.readOnly());
            assertFalse(t.name(), t.title().isEmpty());
        }
        assertEquals(NAMES, names);
    }

    @Test
    public void runAutomationAndSentryAreDestructiveAndOnlyRunAutomationIsNotIdempotent() throws Exception {
        for (McpTool t : ControlTools.all()) {
            boolean automation = "run_automation".equals(t.name());
            boolean sentry = "set_sentry".equals(t.name());
            assertEquals(t.name(), automation || sentry, t.destructive());
            assertEquals(t.name(), !automation, t.idempotent());
        }
    }

    @Test
    public void schemasAreClosedObjectsWithTheContractArguments() throws Exception {
        Map<String, McpTool> tools = byName();
        assertSchema(tools.get("set_climate"), set("on", "temperature_c", "fan_level"), set("on"));
        assertSchema(tools.get("set_charge_limit"), set("percent"), set("percent"));
        assertSchema(tools.get("set_seat_heating"), set("seat", "level"), set("seat", "level"));
        assertSchema(tools.get("set_seat_ventilation"), set("seat", "level"), set("seat", "level"));
        assertSchema(tools.get("set_steering_wheel_heating"), set("on"), set("on"));
        assertSchema(tools.get("set_sentry"), set("armed"), set("armed"));
        assertSchema(tools.get("run_automation"), set("automation_id", "name"), set());
        assertSchema(tools.get("lock_car"), set(), set());
    }

    @Test
    public void schemaRangesMatchWhatTheCarTakes() throws Exception {
        Map<String, McpTool> tools = byName();
        JSONObject climate = props(tools.get("set_climate"));
        assertEquals("boolean", climate.getJSONObject("on").getString("type"));
        assertEquals(17, climate.getJSONObject("temperature_c").getInt("minimum"));
        assertEquals(32, climate.getJSONObject("temperature_c").getInt("maximum"));
        assertEquals("integer", climate.getJSONObject("temperature_c").getString("type"));
        assertEquals(1, climate.getJSONObject("fan_level").getInt("minimum"));
        assertEquals(7, climate.getJSONObject("fan_level").getInt("maximum"));

        JSONObject percent = props(tools.get("set_charge_limit")).getJSONObject("percent");
        assertEquals(50, percent.getInt("minimum"));
        assertEquals(100, percent.getInt("maximum"));
        assertEquals(5, percent.getInt("multipleOf"));

        for (String seatTool : new String[] {"set_seat_heating", "set_seat_ventilation"}) {
            JSONObject seat = props(tools.get(seatTool));
            JSONArray seats = seat.getJSONObject("seat").getJSONArray("enum");
            assertEquals(2, seats.length());
            assertEquals("driver", seats.getString(0));
            assertEquals("passenger", seats.getString(1));
            assertEquals(0, seat.getJSONObject("level").getInt("minimum"));
            assertEquals(3, seat.getJSONObject("level").getInt("maximum"));
        }

        JSONObject automation = props(tools.get("run_automation"));
        assertEquals(64, automation.getJSONObject("automation_id").getInt("maxLength"));
        assertEquals(120, automation.getJSONObject("name").getInt("maxLength"));
    }

    @Test
    public void descriptionsSayWhatGatesThemAndWhatTheyRefuse() throws Exception {
        Map<String, McpTool> tools = byName();
        for (McpTool t : tools.values()) {
            assertTrue(t.name(), t.description().contains("'Allow vehicle control'"));
            assertTrue(t.name(), t.description().contains("control-scoped token"));
            assertTrue(t.name(), t.description().contains("Face ID / fingerprint lock"));
            assertFalse(t.name(), t.description().toLowerCase(java.util.Locale.ROOT).contains("passkey"));
            assertTrue(t.name(), t.description().length() < 1000);
        }
        assertTrue(tools.get("lock_car").description().contains("It never unlocks"));
        assertTrue(tools.get("lock_car").description().contains("never refuses locking"));
        for (String seat : new String[] {"set_seat_heating", "set_seat_ventilation"}) {
            assertTrue(seat, tools.get(seat).description().contains("level 0 (off) to 3"));
            assertTrue(seat, tools.get(seat).description().contains("2 and 3 both mean high"));
            assertFalse(seat, tools.get(seat).description().contains("top setting"));
        }
        String climate = tools.get("set_climate").description();
        assertTrue(climate.contains("Face ID / fingerprint lock covers switching the car on"));
        assertTrue(climate.contains("Ask the user first"));
        assertTrue(climate.contains("car_asleep"));
        assertTrue(tools.get("set_sentry").description().contains("turning it off is refused"));
        String automation = tools.get("run_automation").description();
        assertTrue(automation.contains("candidates"));
        String steps = "only climate, seat, steering-wheel heat, notification, speech, sound,"
                + " locking, Sentry and pause steps";
        assertTrue(automation.contains(steps));
        assertFalse("ambient light fires the owner's ambient-light trigger", automation.contains("ambient"));
        assertTrue(automation.contains("(at most 15 s of pauses and 500 steps)"));
        for (String ruledOut : new String[] {"apps", "media", "volume", "screens", "lights", "doors",
                "windows", "unlocking", "power", "driving settings", "variables", "shell", "web or MQTT"}) {
            assertTrue(ruledOut, automation.contains(ruledOut));
        }
        String listed = null;
        for (McpTool t : ReadTools.all()) {
            if ("get_automations".equals(t.name())) listed = t.description();
        }
        assertNotNull(listed);
        assertTrue("get_automations names the same steps", listed.contains(steps));
        assertFalse(listed.contains("ambient"));
        assertTrue(automation.contains("wait or loop rules it out"));
        assertTrue(automation.contains("can start the climate remotely, which switches the car on."));
        assertFalse("any lock action refuses the run", automation.contains("unless the lock covers power-on"));
        assertTrue(automation.contains("Busy while any other automation is running or due now."));
        assertFalse(automation.contains("running or queued"));
        assertTrue(automation.contains("the owner starts on the car (Run now, a key, voice) stops it too"));
        assertTrue(automation.contains("or the owner changing it stops it at its next step"));
        assertTrue(tools.get("set_sentry").description().contains("as get_sentry_status reports it"));
        assertTrue(tools.get("set_charge_limit").description().contains("reads back"));
    }

    @Test
    public void theCatalogEntitiesTheToolsRunExistAndAreNotSensitive() throws Exception {
        assertEquals(8, ControlLogic.CATALOG_KEYS.size());
        for (String key : ControlLogic.CATALOG_KEYS) {
            VehicleControlCatalog.ControlEntity entity = VehicleControlCatalog.get(key);
            assertNotNull(key, entity);
            assertFalse(key, entity.sensitive);
        }
        for (String never : new String[] {"windows_all", "windows_vent", "tailgate", "sunroof", "sunshade",
                "esp_control", "adas_aeb", "lane_assist", "drive_mode", "powertrain_mode", "child_lock",
                "remote_climate_start"}) {
            assertFalse(never, ControlLogic.CATALOG_KEYS.contains(never));
        }
    }

    private static Map<String, McpTool> byName() {
        Map<String, McpTool> out = new HashMap<>();
        for (McpTool t : ControlTools.all()) out.put(t.name(), t);
        return out;
    }

    private static JSONObject props(McpTool tool) throws Exception {
        return tool.inputSchema().getJSONObject("properties");
    }

    private static void assertSchema(McpTool tool, Set<String> properties, Set<String> required)
            throws Exception {
        JSONObject schema = tool.inputSchema();
        assertEquals(tool.name(), "object", schema.getString("type"));
        assertFalse(tool.name(), schema.getBoolean("additionalProperties"));
        Set<String> declared = new HashSet<>();
        Iterator<String> keys = schema.getJSONObject("properties").keys();
        while (keys.hasNext()) declared.add(keys.next());
        assertEquals(tool.name(), properties, declared);
        Set<String> got = new HashSet<>();
        JSONArray req = schema.optJSONArray("required");
        if (req != null) {
            for (int i = 0; i < req.length(); i++) got.add(req.getString(i));
        }
        assertEquals(tool.name(), required, got);
    }

    private static Set<String> set(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }
}
