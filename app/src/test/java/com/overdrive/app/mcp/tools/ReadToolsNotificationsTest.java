package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.mcp.McpArgs;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * get_notifications: the min_severity floor, `since` strictly newer, newest first with a limit,
 * and only {id, time, category, severity, title, body} leaving the car (links in the text
 * replaced, never the click URL or the data blob).
 */
public class ReadToolsNotificationsTest {

    private static final long NOW = 1791695731000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static JSONObject n(long id, long ts, String category, String severity, String title,
                                String body) throws Exception {
        return new JSONObject()
                .put("id", id)
                .put("ts", ts)
                .put("category", category)
                .put("severity", severity)
                .put("title", title)
                .put("body", body)
                .put("tag", "t" + id)
                .put("url", "/events.html?filter=sentry")
                .put("data", new JSONObject().put("filename", "event_1.mp4").put("lat", 12.97));
    }

    private static List<JSONObject> log() throws Exception {
        return new ArrayList<>(Arrays.asList(
                n(1, NOW - 50_000, "vehicle.charging.started", "info", "Charging started", "7 kW AC"),
                n(2, NOW - 40_000, "surveillance.motion.alert", "warn", "Person near the car",
                        "Rear camera. Watch https://abc-def.trycloudflare.com/events.html now"),
                n(3, NOW - 30_000, "vehicle.security.login.failed", "critical", "Ten failed sign-ins",
                        "From 203.0.113.9\nin one minute"),
                n(4, NOW - 20_000, "storage.write.error", "warn", "SD card error", "www.example.com/help")));
    }

    @Test
    public void defaultIsEverythingNewestFirstWithOnlySafeFields() throws Exception {
        JSONObject out = ReadMap.notifications(log(), 0L, null, 20, IST);
        JSONArray list = out.getJSONArray("notifications");
        assertEquals(4, list.length());
        assertEquals(4, out.getInt("count"));
        assertFalse(out.getBoolean("more"));
        assertEquals(4, list.getJSONObject(0).getLong("id"));
        assertEquals(1, list.getJSONObject(3).getLong("id"));

        JSONObject first = list.getJSONObject(0);
        assertEquals("2026-10-11T10:45:11+05:30", first.getString("time"));
        assertEquals("storage.write.error", first.getString("category"));
        assertEquals("warn", first.getString("severity"));
        assertEquals("SD card error", first.getString("title"));
        assertEquals("[link]", first.getString("body"));
        assertEquals("only the six fields", 6, first.length());

        JSONObject motion = list.getJSONObject(2);
        assertEquals("Rear camera. Watch [link] now", motion.getString("body"));
        JSONObject login = list.getJSONObject(1);
        assertEquals("From 203.0.113.9 in one minute", login.getString("body"));

        String text = out.toString();
        assertFalse(text.contains("trycloudflare"));
        assertFalse(text.contains("events.html"));
        assertFalse(text.contains("event_1"));
        assertFalse(text.contains("12.97"));
        assertFalse(text.contains("\"tag\""));
    }

    @Test
    public void minSeverityFloor() throws Exception {
        assertEquals(Arrays.asList("info", "warn", "critical"), ReadMap.severitiesFrom(null));
        assertEquals(Arrays.asList("info", "warn", "critical"), ReadMap.severitiesFrom("info"));
        assertEquals(Arrays.asList("warn", "critical"), ReadMap.severitiesFrom("warn"));
        assertEquals(Arrays.asList("critical"), ReadMap.severitiesFrom("critical"));

        JSONArray warn = ReadMap.notifications(log(), 0L, "warn", 20, IST).getJSONArray("notifications");
        assertEquals(3, warn.length());
        for (int i = 0; i < warn.length(); i++) {
            assertFalse("info".equals(warn.getJSONObject(i).getString("severity")));
        }
        JSONArray critical = ReadMap.notifications(log(), 0L, "critical", 20, IST).getJSONArray("notifications");
        assertEquals(1, critical.length());
        assertEquals(3, critical.getJSONObject(0).getLong("id"));
    }

    @Test
    public void sinceAndLimit() throws Exception {
        // Passing back the shown time of #2 (10:45:11 is #4, 10:44:51 is #2) returns only newer ones.
        Long since = ReadFormat.parseIso("2026-10-11T10:44:51+05:30", IST);
        JSONObject out = ReadMap.notifications(log(), ReadFormat.afterSecond(since), null, 20, IST);
        JSONArray list = out.getJSONArray("notifications");
        assertEquals(2, list.length());
        assertEquals(4, list.getJSONObject(0).getLong("id"));
        assertEquals(3, list.getJSONObject(1).getLong("id"));

        JSONObject limited = ReadMap.notifications(log(), 0L, null, 1, IST);
        assertEquals(1, limited.getInt("count"));
        assertTrue(limited.getBoolean("more"));
        assertEquals(4, limited.getJSONArray("notifications").getJSONObject(0).getLong("id"));

        // Two severity queries merged (warn + critical) still come back newest first.
        List<JSONObject> merged = new ArrayList<>();
        merged.add(log().get(2));
        merged.add(log().get(1));
        merged.add(log().get(3));
        JSONArray m = ReadMap.notifications(merged, 0L, "warn", 2, IST).getJSONArray("notifications");
        assertEquals(4, m.getJSONObject(0).getLong("id"));
        assertEquals(3, m.getJSONObject(1).getLong("id"));
    }

    @Test
    public void oddCategoriesAndEmptyTextAreDropped() throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        rows.add(n(9, NOW, "weird category with spaces", "info", "   ", null));
        JSONObject one = ReadMap.notifications(rows, 0L, null, 5, IST)
                .getJSONArray("notifications").getJSONObject(0);
        assertFalse(one.has("category"));
        assertFalse(one.has("title"));
        assertFalse(one.has("body"));
        assertEquals("info", one.getString("severity"));
    }

    @Test
    public void textIsCleanedAndClipped() {
        assertEquals("a b", ReadFormat.text("a\0\tb", 50));
        assertEquals("go to [link] or [link]", ReadFormat.text("go to http://x.y/z or WWW.Example.org", 50));
        assertEquals("abcd…", ReadFormat.text("abcdefgh", 5));
        assertNull(ReadFormat.text(" \n ", 5));
        assertNull(ReadFormat.text(null, 5));
    }

    @Test
    public void notificationArgumentsAreValidated() throws Exception {
        ReadTools.NotificationArgs d = ReadTools.notificationArgs(new JSONObject(), IST);
        assertNull(d.since);
        assertNull(d.minSeverity);
        assertEquals(20, d.limit);
        ReadTools.NotificationArgs a = ReadTools.notificationArgs(new JSONObject()
                .put("min_severity", "WARN").put("limit", 50).put("since", "2026-10-11"), IST);
        assertEquals("warn", a.minSeverity);
        assertEquals(50, a.limit);
        assertEquals(Long.valueOf(1791657000000L), a.since);

        invalid(new JSONObject().put("min_severity", "high"));
        invalid(new JSONObject().put("min_severity", true));
        invalid(new JSONObject().put("limit", 51));
        invalid(new JSONObject().put("limit", 0));
        invalid(new JSONObject().put("since", "soon"));
    }

    private static void invalid(JSONObject args) {
        try {
            ReadTools.notificationArgs(args, IST);
            fail("accepted " + args);
        } catch (McpArgs.Invalid expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
    }
}
