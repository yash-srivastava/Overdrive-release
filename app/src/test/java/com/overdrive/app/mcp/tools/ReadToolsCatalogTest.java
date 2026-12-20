package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The read tools as the catalog fixes them: names in order, READ scope in the read bucket,
 * read-only and idempotent, closed schemas with exactly the documented arguments, and unknown
 * arguments refused before anything on the car is read.
 */
public class ReadToolsCatalogTest {

    private static final List<String> NAMES = Arrays.asList(
            "get_vehicle_status", "get_location", "get_sentry_status", "list_sentry_events",
            "get_recording_status", "get_automations", "get_health", "get_notifications",
            "list_trips", "list_saved_places");

    @Test
    public void catalogNamesScopesAndHints() {
        List<String> names = new ArrayList<>();
        for (McpTool t : ReadTools.all()) {
            names.add(t.name());
            assertTrue(t.name().matches("^[a-z][a-z0-9_]{2,47}$"));
            assertEquals(McpScope.READ, t.scope());
            assertEquals("read", t.rateBucket());
            assertTrue(t.readOnly());
            assertTrue(t.idempotent());
            assertFalse(t.destructive());
            assertTrue(t.title().length() > 2);
            assertTrue(t.name() + " needs a real description", t.description().length() > 60);
            assertFalse(t.description().contains("http"));
        }
        assertEquals(NAMES, names);
    }

    @Test
    public void schemasAreClosedWithTheDocumentedArguments() throws Exception {
        for (McpTool t : ReadTools.all()) {
            JSONObject s = t.inputSchema();
            assertEquals("object", s.getString("type"));
            assertFalse(s.getBoolean("additionalProperties"));
            JSONObject p = s.getJSONObject("properties");
            switch (t.name()) {
                case "list_sentry_events":
                    assertEquals(2, p.length());
                    assertEquals(1, p.getJSONObject("limit").getInt("minimum"));
                    assertEquals(20, p.getJSONObject("limit").getInt("maximum"));
                    assertEquals("string", p.getJSONObject("since").getString("type"));
                    break;
                case "get_notifications":
                    assertEquals(3, p.length());
                    assertEquals(50, p.getJSONObject("limit").getInt("maximum"));
                    assertEquals(3, p.getJSONObject("min_severity").getJSONArray("enum").length());
                    break;
                case "list_trips":
                    assertEquals(1, p.length());
                    assertEquals(10, p.getJSONObject("limit").getInt("maximum"));
                    break;
                default:
                    assertEquals(t.name() + " takes no arguments", 0, p.length());
            }
            assertFalse("no argument is required", s.has("required"));
        }
    }

    @Test
    public void unknownOrBadArgumentsAreRefusedBeforeAnyRead() throws Exception {
        for (McpTool t : ReadTools.all()) {
            try {
                t.call(new JSONObject().put("unexpected", 1), null);
                fail(t.name() + " accepted an unknown argument");
            } catch (McpArgs.Invalid expected) {
                assertTrue(expected.getMessage().contains("unexpected"));
            }
        }
        refused("list_sentry_events", new JSONObject().put("limit", 99));
        refused("list_sentry_events", new JSONObject().put("since", "not a time"));
        refused("get_notifications", new JSONObject().put("min_severity", "everything"));
        refused("list_trips", new JSONObject().put("limit", 11));
        refused("list_trips", new JSONObject().put("limit", -1));
    }

    private static void refused(String name, JSONObject args) throws Exception {
        for (McpTool t : ReadTools.all()) {
            if (!t.name().equals(name)) continue;
            try {
                t.call(args, null);
                fail(name + " accepted " + args);
            } catch (McpArgs.Invalid expected) {
                return;
            }
        }
        fail("no tool " + name);
    }
}
