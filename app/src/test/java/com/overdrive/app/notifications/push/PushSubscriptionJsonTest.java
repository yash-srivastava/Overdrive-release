package com.overdrive.app.notifications.push;

import com.overdrive.app.notifications.NotificationEvent;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class PushSubscriptionJsonTest {
    private final PushSubscription sub = new PushSubscription("device", "https://example.invalid",
            new byte[65], new byte[16], null, 123L);

    @Test
    public void publicMetadataContainsPreferencesButNotDeliveryCredentials() throws Exception {
        sub.lastSeenAt = 456L;
        sub.minSeverity = NotificationEvent.Severity.WARN;
        sub.mutedCategories.add("vehicle.door");
        sub.quietHours = new PushSubscription.QuietHours(1200, 360, false);
        JSONObject json = sub.toPublicJson();
        assertEquals("device", json.getString("id"));
        assertEquals("", json.getString("label"));
        assertEquals(123L, json.getLong("createdAt"));
        assertEquals(456L, json.getLong("lastSeenAt"));
        assertEquals("warn", json.getString("minSeverity"));
        assertEquals("vehicle.door", json.getJSONArray("mutedCategories").getString(0));
        JSONObject quiet = json.getJSONObject("quietHours");
        assertEquals(1200, quiet.getInt("startMin"));
        assertEquals(360, quiet.getInt("endMin"));
        assertFalse(quiet.getBoolean("allowCritical"));
        assertFalse(json.has("endpoint"));
        assertFalse(json.has("p256dh"));
        assertFalse(json.has("auth"));
        assertEquals(7, json.length());
    }

    @Test
    public void preferenceUpdatesKeepOmittedValuesAndAllowExplicitClearing() throws Exception {
        sub.applyPreferences(new JSONObject().put("minSeverity", "WARN")
                .put("mutedCategories", new JSONArray().put("vehicle.door"))
                .put("quietHours", new JSONObject().put("startMin", 100).put("endMin", 200)));
        sub.applyPreferences(new JSONObject().put("minSeverity", "invalid"));
        assertEquals(NotificationEvent.Severity.WARN, sub.minSeverity);
        assertTrue(sub.mutedCategories.contains("vehicle.door"));
        assertTrue(sub.quietHours.allowCritical);
        sub.applyPreferences(new JSONObject().put("quietHours", JSONObject.NULL)
                .put("mutedCategories", new JSONArray()));
        assertEquals(NotificationEvent.Severity.WARN, sub.minSeverity);
        assertTrue(sub.mutedCategories.isEmpty());
        assertNull(sub.quietHours);
        assertFalse(sub.toPublicJson().has("quietHours"));
    }
}
