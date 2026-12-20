package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.Automation;
import com.overdrive.app.automation.AutomationCategories;
import com.overdrive.app.automation.AutomationCondition;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class AppRunningConditionTest {
    private static final String PKG = "com.example.music";
    private static final EventData KEY = new EventData("appRunning", Collections.singletonMap("package", PKG));

    @Test public void parsesThePackageAndAnOnOffValue() throws Exception {
        AppRunningCondition c = new AppRunningCondition();
        AutomationCondition parsed = c.automationCondition(condition(" " + PKG + " ", "eq", "off"));
        assertNotNull(parsed);
        assertEquals(KEY, parsed.getEventData());
        assertEquals("eq", parsed.getComparator());
        assertEquals("off", parsed.getValue());
        assertNotNull(c.automationCondition(condition(PKG, "neq", "on")));
        assertEquals(KEY, c.eventData(new JSONObject().put("variables", new JSONObject().put("package", PKG))));
        // a flow step's ${signal:...} address reads the same key
        assertEquals(KEY, AutomationCondition.resolveSignalAddress("${signal:appRunning:package=" + PKG + "}"));
    }

    @Test public void rejectsBadPackagesValuesAndComparators() throws Exception {
        AppRunningCondition c = new AppRunningCondition();
        assertNull(c.eventData(new JSONObject()));
        assertNull(c.automationCondition(condition(" ", "eq", "on")));
        assertNull(c.automationCondition(condition("com.example\"x", "eq", "on")));
        assertNull(c.automationCondition(condition("com.example/music", "eq", "on")));
        assertNull(c.automationCondition(condition(PKG, "eq", "true")));
        assertNull(c.automationCondition(condition(PKG, "gt", "on")));
        assertNull(c.automationCondition(new JSONObject()
                .put("variables", new JSONObject().put("package", PKG)).put("comparator", "eq")));
    }

    @Test public void isARegisteredConditionOnlySignal() {
        Conditions conditions = new Conditions();
        EventCondition c = conditions.getCondition(AppRunningCondition.TYPE);
        assertTrue(c instanceof AppRunningCondition);
        assertTrue(conditions.isAdvertised(AppRunningCondition.TYPE));
        assertFalse(c.canTrigger());
        assertTrue(c.canCondition());
        assertEquals(AutomationCategories.SYSTEM, AutomationCategories.forId(AppRunningCondition.TYPE));
    }

    @Test public void schemaOffersTheAppPickerAsAConditionOnly() throws Exception {
        JSONArray schema = new Conditions().toJson();
        assertNull(option(section(schema, "triggers"), AppRunningCondition.TYPE));
        JSONObject option = option(section(schema, "conditions"), AppRunningCondition.TYPE);
        assertNotNull(option);
        assertEquals(AutomationCategories.SYSTEM, option.getString("category"));
        assertFalse(option.has("mqtt"));
        JSONArray variables = option.getJSONArray("variables");
        assertEquals(1, variables.length());
        assertEquals("package", variables.getJSONObject(0).getString("id"));
        assertEquals("app", variables.getJSONObject(0).getString("type"));
        JSONObject value = option.getJSONObject("value");
        assertEquals("enum", value.getString("type"));
        assertEquals("on", value.getJSONArray("options").getJSONObject(0).getString("id"));
        assertEquals("off", value.getJSONArray("options").getJSONObject(1).getString("id"));
        JSONArray comparators = option.getJSONObject("comparator").getJSONArray("options");
        assertEquals(2, comparators.length());
        assertEquals("eq", comparators.getJSONObject(0).getString("id"));
        assertEquals("neq", comparators.getJSONObject(1).getString("id"));
    }

    @Test public void anAutomationUsesItAsAConditionButNotAsATrigger() throws Exception {
        // "When the call ends, open the music app unless it is already running."
        JSONObject automation = new JSONObject()
                .put("name", "Open music")
                .put("triggers", new JSONArray().put(new JSONObject()
                        .put("type", "callState").put("variables", new JSONObject())))
                .put("conditions", new JSONArray().put(condition(PKG, "eq", "off")))
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject()
                        .put("type", "openApp").put("variables", new JSONObject().put("package", PKG))));
        Automation parsed = Automation.fromJson(automation);
        assertNotNull(parsed);
        JSONObject stored = parsed.toJson().getJSONArray("conditions").getJSONObject(0);
        assertEquals(AppRunningCondition.TYPE, stored.getString("type"));
        assertEquals(PKG, stored.getJSONObject("variables").getString("package"));
        assertEquals("off", stored.getString("value"));

        automation.put("triggers", new JSONArray().put(new JSONObject().put("type", AppRunningCondition.TYPE)
                .put("variables", new JSONObject().put("package", PKG))));
        assertNull(Automation.fromJson(automation));
    }

    @Test public void everyLabelHasAnEnglishString() throws Exception {
        JSONObject english = new JSONObject(new String(Files.readAllBytes(
                Paths.get("src/main/assets/server-i18n/en.json")), StandardCharsets.UTF_8))
                .getJSONObject("automation");
        for (String key : new String[] {"app_running", "app_running_description", "app_running_package",
                "app_running_on", "app_running_off", "state"}) {
            assertFalse(key, english.optString(key).isEmpty());
        }
    }

    private static JSONObject condition(String pkg, String comparator, String value) throws Exception {
        return new JSONObject()
                .put("type", AppRunningCondition.TYPE)
                .put("variables", new JSONObject().put("package", pkg))
                .put("comparator", comparator)
                .put("value", value);
    }

    private static JSONArray section(JSONArray schema, String id) {
        for (int i = 0; i < schema.length(); i++) {
            JSONObject s = schema.optJSONObject(i);
            if (s != null && id.equals(s.optString("id"))) return s.optJSONArray("options");
        }
        throw new AssertionError("no " + id + " section");
    }

    private static JSONObject option(JSONArray options, String id) {
        for (int i = 0; i < options.length(); i++) {
            JSONObject o = options.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }
}
