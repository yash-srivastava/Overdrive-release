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

import java.util.List;

public class NavigationToolsArgsTest {

    private static JSONObject args(String json) throws Exception {
        return new JSONObject(json);
    }

    private static void assertInvalid(String json, String messagePart) throws Exception {
        try {
            NavigationTools.parse(args(json));
            fail("expected invalid: " + json);
        } catch (McpArgs.Invalid e) {
            assertTrue(e.getMessage(), e.getMessage().contains(messagePart));
        }
    }

    @Test
    public void coordinatesWithALabel() throws Exception {
        NavigationTools.Request r = NavigationTools.parse(args("{\"lat\":-36.8485,\"lon\":174.7633,\"label\":\"Dentist\"}"));
        assertEquals(NavigationTools.FROM_COORDINATES, r.from);
        assertEquals(-36.8485, r.lat, 1e-9);
        assertEquals(174.7633, r.lon, 1e-9);
        assertEquals("Dentist", r.label);
    }

    @Test
    public void anAddressOrASavedPlaceAlone() throws Exception {
        NavigationTools.Request a = NavigationTools.parse(args("{\"address\":\"  12 High St, Auckland  \"}"));
        assertEquals(NavigationTools.FROM_ADDRESS, a.from);
        assertEquals("12 High St, Auckland", a.address);
        assertEquals("", a.label);
        NavigationTools.Request p = NavigationTools.parse(args("{\"place\":\"Home\"}"));
        assertEquals(NavigationTools.FROM_PLACE, p.from);
        assertEquals("Home", p.place);
    }

    @Test
    public void exactlyOneWayToNameThePlace() throws Exception {
        assertInvalid("{}", "Send one of");
        assertInvalid("{\"label\":\"x\"}", "Send one of");
        assertInvalid("{\"lat\":1,\"lon\":2,\"address\":\"x\"}", "only one");
        assertInvalid("{\"address\":\"x\",\"place\":\"Home\"}", "only one");
        assertInvalid("{\"lat\":1,\"lon\":2,\"place\":\"Home\"}", "only one");
        assertInvalid("{\"lat\":1}", "together");
        assertInvalid("{\"lon\":2}", "together");
        assertInvalid("{\"lat\":1,\"address\":\"x\"}", "together");
    }

    @Test
    public void nullOrEmptyCountsAsNotSent() throws Exception {
        NavigationTools.Request r = NavigationTools.parse(args("{\"lat\":1.5,\"lon\":2.5,\"address\":\"\",\"place\":null}"));
        assertEquals(NavigationTools.FROM_COORDINATES, r.from);
        try {
            NavigationTools.parse(null);
            fail("no arguments at all is refused");
        } catch (McpArgs.Invalid expected) {
            assertTrue(expected.getMessage().contains("Send one of"));
        }
    }

    @Test
    public void unknownArgumentsAreRefused() throws Exception {
        assertInvalid("{\"lat\":1,\"lon\":2,\"navigate\":true}", "Unknown argument");
        assertInvalid("{\"lat\":1,\"lng\":2}", "Unknown argument");
    }

    @Test
    public void coordinatesMustBeARealPoint() throws Exception {
        assertInvalid("{\"lat\":91,\"lon\":0}", "between");
        assertInvalid("{\"lat\":0,\"lon\":-181}", "between");
        assertInvalid("{\"lat\":\"1.5\",\"lon\":2}", "must be a number");
        assertInvalid("{\"lat\":0,\"lon\":0}", "not a destination");
    }

    @Test
    public void addressAndPlaceAreBoundedPlainText() throws Exception {
        StringBuilder longAddress = new StringBuilder();
        for (int i = 0; i < 201; i++) longAddress.append('a');
        assertInvalid("{\"address\":\"" + longAddress + "\"}", "longer than 200");
        assertInvalid("{\"address\":\"12 High St\\nAuckland\"}", "control characters");
        assertInvalid("{\"address\":42}", "must be a string");
        StringBuilder longPlace = new StringBuilder();
        for (int i = 0; i < 101; i++) longPlace.append('p');
        assertInvalid("{\"place\":\"" + longPlace + "\"}", "longer than 100");
    }

    @Test
    public void linksAreNotAddresses() throws Exception {
        assertInvalid("{\"address\":\"https://maps.app.goo.gl/abc\"}", "not a link");
        assertInvalid("{\"address\":\"http://192.168.1.1/x?maps.app.goo.gl\"}", "not a link");
        assertInvalid("{\"address\":\"www.example.com/place\"}", "not a link");
        assertInvalid("{\"address\":\"goo.gl/maps/xyz\"}", "not a link");
        assertFalse(NavigationTools.looksLikeLink("WWW Hotel, 5 Main Street"));
        assertFalse(NavigationTools.looksLikeLink("12 High St, Auckland"));
    }

    @Test
    public void theLabelIsCleanedNotInterpreted() throws Exception {
        NavigationTools.Request r = NavigationTools.parse(args(
                "{\"place\":\"Home\",\"label\":\"  Dentist\\n\\t3pm \\u202Eevil\\u202C <b>x</b>  \"}"));
        assertEquals("Dentist 3pm evil <b>x</b>", r.label);
        assertEquals("", NavigationTools.parse(args("{\"place\":\"Home\",\"label\":\"\\u200B\\u2066 \\n\"}")).label);
        assertEquals("", NavigationTools.parse(args("{\"place\":\"Home\",\"label\":null}")).label);
        assertInvalid("{\"place\":\"Home\",\"label\":7}", "must be a string");
    }

    @Test
    public void aLongLabelIsCappedAndAHugeOneRefused() throws Exception {
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < 90; i++) label.append('L');
        String capped = NavigationTools.parse(args("{\"place\":\"Home\",\"label\":\"" + label + "\"}")).label;
        assertEquals(60, capped.codePointCount(0, capped.length()));
        assertTrue(capped.endsWith("…"));
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 1001; i++) huge.append('h');
        assertInvalid("{\"place\":\"Home\",\"label\":\"" + huge + "\"}", "longer than 60");
    }

    @Test
    public void toolsAreTheContractOnes() throws Exception {
        List<McpTool> tools = NavigationTools.all();
        assertEquals(2, tools.size());
        McpTool set = tools.get(0);
        McpTool cancel = tools.get(1);
        assertEquals("set_destination", set.name());
        assertEquals("cancel_destination", cancel.name());
        for (McpTool t : tools) {
            assertTrue(t.name(), t.name().matches("^[a-z][a-z0-9_]{2,47}$"));
            assertEquals(McpScope.CONTROL, t.scope());
            assertEquals("control", t.rateBucket());
            assertFalse(t.readOnly());
            assertFalse(t.destructive());
            assertFalse(t.inputSchema().optBoolean("additionalProperties", true));
        }
        assertFalse(set.idempotent());
        assertTrue(cancel.idempotent());
        assertTrue(set.description().contains("NEVER starts navigation"));
        assertTrue(set.description().contains("expire after 12 h"));
        assertTrue(set.description().contains("exactly one of lat+lon, address or place"));
        JSONObject schema = set.inputSchema();
        assertEquals(1, schema.getInt("minProperties"));
        JSONObject pairs = schema.getJSONObject("dependentRequired");
        assertEquals("lon", pairs.getJSONArray("lat").getString(0));
        assertEquals("lat", pairs.getJSONArray("lon").getString(0));
        assertEquals(2, pairs.length());
        assertEquals("Drop the queued destination, if any.", cancel.description());
        JSONObject props = set.inputSchema().getJSONObject("properties");
        for (String key : NavigationTools.SET_KEYS) assertTrue(key, props.has(key));
        assertEquals(NavigationTools.SET_KEYS.size(), props.length());
        assertEquals(60, props.getJSONObject("label").getInt("maxLength"));
        assertEquals(200, props.getJSONObject("address").getInt("maxLength"));
        assertEquals(0, cancel.inputSchema().getJSONObject("properties").length());
    }
}
