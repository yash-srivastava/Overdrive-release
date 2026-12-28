package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.notifications.NotificationEvent.Severity;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;

public class HomeAssistantEventsTest {

    private static NotificationEvent event(String category, JSONObject data) {
        return new NotificationEvent(category, Severity.WARN, "Title", "At -1.23456, 2.34567", "tag", "/page", data);
    }

    @Test
    public void everyCategoryIsInOneGroupExceptProximityUnlock() throws Exception {
        Path file = Paths.get("src/main/assets/notifications-categories.json");
        if (!Files.exists(file)) file = Paths.get("app").resolve(file);
        JSONArray categories = new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
                .getJSONArray("categories");
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < categories.length(); i++) expected.add(categories.getJSONObject(i).getString("id"));
        assertTrue(expected.remove("vehicle.security.remote_access"));

        Set<String> sent = new HashSet<>();
        for (HomeAssistantEvents.Group group : HomeAssistantEvents.GROUPS) {
            for (String type : group.types) assertTrue(type + " is in two groups", sent.add(type));
        }
        assertEquals(expected, sent);
    }

    @Test
    public void onlyTheNamedFieldsAreSent() throws Exception {
        JSONObject sent = new JSONObject(HomeAssistantEvents.payload(
                event("vehicle.security.login.failed", new JSONObject().put("address", "203.0.113.7"))));
        assertEquals(4, sent.length());
        assertEquals("vehicle.security.login.failed", sent.getString("event_type"));
        assertEquals("warn", sent.getString("severity"));
        assertEquals("Title", sent.getString("title"));
        assertTrue(sent.getString("time").endsWith("Z"));
    }

    @Test
    public void onlyTheEndOfAChargeAlsoSaysWhy() throws Exception {
        JSONObject data = new JSONObject().put("reason", "finished").put("stateName", "Fertig").put("socPercent", 80);
        JSONObject stopped = new JSONObject(HomeAssistantEvents.payload(event("vehicle.charging.stopped", data)));
        assertEquals("finished", stopped.getString("reason"));
        assertEquals(5, stopped.length());
        assertEquals(4, new JSONObject(HomeAssistantEvents.payload(event("vehicle.charging.fault", data))).length());
        assertEquals("unknown", new JSONObject(HomeAssistantEvents.payload(
                event("vehicle.charging.stopped", null))).getString("reason"));
    }

    @Test
    public void suppressedTestAndProximityUnlockEventsStayHere() throws Exception {
        assertEquals("sentry", HomeAssistantEvents.groupOf(event("surveillance.impact", null)).key);
        assertNull(HomeAssistantEvents.groupOf(event("surveillance.impact", null).suppressPush()));
        assertNull(HomeAssistantEvents.groupOf(
                event("surveillance.impact", new JSONObject().put("test", true))));
        assertNull(HomeAssistantEvents.groupOf(event("vehicle.security.remote_access", null)));
        assertNull(HomeAssistantEvents.groupOf(event("not.a.category", null)));
    }

    @Test
    public void theEntitiesAreOnlyAnnouncedWhenSwitchedOn() throws Exception {
        assertFalse(components(false).has("event_charging"));
        JSONObject charging = components(true).getJSONObject("event_charging");
        assertEquals("event", charging.getString("p"));
        assertEquals("base/event/charging", charging.getString("state_topic"));
        assertEquals(4, charging.getJSONArray("event_types").length());
    }

    private static JSONObject components(boolean events) throws Exception {
        return new JSONObject(HomeAssistantDiscovery.buildBundle("device", null, null, null, "base",
                new JSONObject(), null, false, events)).getJSONObject("cmps");
    }

    @Test
    public void theSwitchIsOffByDefaultAndNeedsDiscovery() throws Exception {
        assertFalse(MqttConnectionConfig.fromJson(
                new JSONObject().put("homeAssistantDiscovery", true)).isEventsEnabled());
        MqttConnectionConfig on = MqttConnectionConfig.fromJson(new JSONObject()
                .put("homeAssistantDiscovery", true).put("homeAssistantEvents", true));
        assertTrue(on.isEventsEnabled());
        on.homeAssistantDiscovery = false;
        assertFalse(on.isEventsEnabled());
    }
}
