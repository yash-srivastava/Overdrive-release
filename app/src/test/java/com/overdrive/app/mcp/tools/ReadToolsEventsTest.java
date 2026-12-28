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
 * list_sentry_events and get_sentry_status: Sentry/Proximity rows only, newest first, `since`
 * strictly newer at whole-second precision (a shown time passed back never repeats an event),
 * the limit with a "more" flag, no paths or URLs, and the not-armed reasons in priority order.
 */
public class ReadToolsEventsTest {

    private static final long NOW = 1791695731000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static JSONObject row(String id, String type, long ts) throws Exception {
        return new JSONObject()
                .put("id", id)
                .put("type", type)
                .put("timestamp", ts)
                .put("available", true)
                .put("path", "/storage/0000-0000/Overdrive/sentry/event_x.mp4")
                .put("filename", "event_x.mp4")
                .put("videoUrl", "/video/id/" + id)
                .put("thumbnailUrl", "/thumb/id/" + id)
                .put("startLat", 12.97)
                .put("startLng", 77.59);
    }

    private static List<JSONObject> rows() throws Exception {
        return new ArrayList<>(Arrays.asList(
                row("a1", "sentry", NOW - 600_000).put("cameras", new JSONArray().put("rear").put("left"))
                        .put("heroThumbnailName", "event_x.jpg")
                        .put("start", NOW - 600_000).put("end", NOW - 584_500)
                        .put("personCount", 1)
                        .put("actors", new JSONArray().put(new JSONObject().put("class", "person"))
                                .put(new JSONObject().put("class", "vehicle")))
                        .put("peakSeverity", "CRITICAL")
                        .put("place", new JSONObject().put("short", "Marina Bay").put("displayName", "1 Street")),
                row("n1", "normal", NOW - 300_000),
                row("p1", "proximity", NOW - 120_250).put("available", false),
                row("r1", "replay", NOW - 60_000),
                row("a0", "sentry", NOW - 3_600_000)));
    }

    @Test
    public void onlySentryAndProximityNewestFirstWithoutPathsOrUrls() throws Exception {
        JSONObject out = ReadMap.events(rows(), 0L, 10, IST);
        JSONArray ev = out.getJSONArray("events");
        assertEquals(3, ev.length());
        assertEquals(3, out.getInt("count"));
        assertFalse(out.getBoolean("more"));
        assertEquals("p1", ev.getJSONObject(0).getString("id"));
        assertEquals("proximity", ev.getJSONObject(0).getString("kind"));
        assertFalse("its video is on a volume that isn't mounted", ev.getJSONObject(0).getBoolean("hasSnapshot"));
        assertFalse(ev.getJSONObject(0).getBoolean("videoAvailable"));
        assertEquals("a1", ev.getJSONObject(1).getString("id"));
        assertEquals("a0", ev.getJSONObject(2).getString("id"));

        JSONObject a1 = ev.getJSONObject(1);
        assertEquals("sentry", a1.getString("kind"));
        assertEquals("2026-10-11T10:35:31+05:30", a1.getString("time"));
        assertEquals("rear", a1.getString("camera"));
        assertEquals(2, a1.getJSONArray("cameras").length());
        assertEquals(16, a1.getInt("durationSec"));
        assertTrue("its detection still is stored", a1.getBoolean("hasSnapshot"));
        assertTrue(a1.getBoolean("videoAvailable"));
        JSONObject a0 = ev.getJSONObject(2);
        assertFalse("no stored still: a frame has to be cut from the video", a0.getBoolean("hasSnapshot"));
        assertTrue(a0.getBoolean("videoAvailable"));
        JSONArray detected = a1.getJSONArray("detected");
        assertEquals(2, detected.length());
        assertEquals("person", detected.getString(0));
        assertEquals("vehicle", detected.getString(1));
        assertEquals("critical", a1.getString("severity"));
        assertEquals("Marina Bay", a1.getString("place"));

        String text = out.toString();
        assertFalse(text.contains("storage"));
        assertFalse(text.contains("/video"));
        assertFalse(text.contains("/thumb"));
        assertFalse(text.contains("Url"));
        assertFalse(text.contains("12.97"));
        assertFalse(text.contains("1 Street"));
        assertFalse(text.contains("event_x"));
    }

    @Test
    public void sinceIsStrictlyNewerAtWholeSeconds() throws Exception {
        // The agent passes back the time it was shown for p1 (10:43:30, the .750 dropped).
        Long since = ReadFormat.parseIso("2026-10-11T10:43:30+05:30", IST);
        long from = ReadFormat.afterSecond(since);
        assertEquals(0, ReadMap.events(rows(), from, 10, IST).getInt("count"));

        Long earlier = ReadFormat.parseIso("2026-10-11T10:35:31+05:30", IST);
        JSONObject out = ReadMap.events(rows(), ReadFormat.afterSecond(earlier), 10, IST);
        assertEquals(1, out.getInt("count"));
        assertEquals("p1", out.getJSONArray("events").getJSONObject(0).getString("id"));
    }

    @Test
    public void limitKeepsTheNewestAndSaysMore() throws Exception {
        JSONObject out = ReadMap.events(rows(), 0L, 2, IST);
        assertEquals(2, out.getInt("count"));
        assertTrue(out.getBoolean("more"));
        assertEquals("p1", out.getJSONArray("events").getJSONObject(0).getString("id"));
        assertEquals("a1", out.getJSONArray("events").getJSONObject(1).getString("id"));
    }

    @Test
    public void unsortedInputIsSortedAndBadRowsSkipped() throws Exception {
        List<JSONObject> in = new ArrayList<>();
        in.add(row("old", "sentry", NOW - 10_000));
        in.add(row("new", "sentry", NOW - 1_000));
        in.add(new JSONObject().put("type", "sentry").put("timestamp", NOW));
        in.add(row("zero", "sentry", 0));
        in.add(null);
        JSONArray ev = ReadMap.events(in, 0L, 10, IST).getJSONArray("events");
        assertEquals(2, ev.length());
        assertEquals("new", ev.getJSONObject(0).getString("id"));
        assertNull(ReadMap.event(row("x", "normal", NOW), IST));
    }

    @Test
    public void sinceParsing() throws Exception {
        long t = 1791695700000L; // 10:45:00 IST = 05:15:00 UTC
        assertEquals(Long.valueOf(t), ReadFormat.parseIso("2026-10-11T10:45:00+05:30", IST));
        assertEquals(Long.valueOf(t), ReadFormat.parseIso("2026-10-11T05:15:00Z", IST));
        assertEquals(Long.valueOf(t), ReadFormat.parseIso("2026-10-11T05:15:00.000Z", IST));
        assertEquals(Long.valueOf(t), ReadFormat.parseIso("2026-10-11 10:45:00+05:30", IST));
        assertEquals("no offset = the car's zone", Long.valueOf(t), ReadFormat.parseIso("2026-10-11T10:45:00", IST));
        assertEquals(Long.valueOf(t), ReadFormat.parseIso("2026-10-11T10:45+05:30", IST));
        assertEquals(Long.valueOf(1791657000000L), ReadFormat.parseIso("2026-10-11", IST));
        assertNull(ReadFormat.parseIso("yesterday", IST));
        assertNull(ReadFormat.parseIso("1791695700000", IST));
        assertEquals(t + 1000, ReadFormat.afterSecond(t));
        assertEquals(t + 1000, ReadFormat.afterSecond(t + 999));
        assertEquals("2026-10-11T10:45:00+05:30", ReadFormat.iso(t, IST));
        assertEquals("2026-10-11T05:15:00+00:00", ReadFormat.iso(t, ZoneId.of("UTC")));
        assertNull(ReadFormat.iso(0, IST));
        assertNull("before 2020 the clock wasn't set", ReadFormat.iso(1230768000000L, IST));
        assertEquals("2020-01-01T05:30:00+05:30", ReadFormat.iso(ReadFormat.CLOCK_FLOOR_MS, IST));
    }

    @Test
    public void eventFromAnUnsetClockHasNoTime() throws Exception {
        JSONObject e = ReadMap.event(row("old", "sentry", 1230768000000L), IST);
        assertEquals("old", e.getString("id"));
        assertFalse(e.has("time"));
    }

    @Test
    public void eventArgumentsAreValidated() throws Exception {
        ReadTools.EventsArgs d = ReadTools.eventsArgs(new JSONObject(), IST);
        assertNull(d.since);
        assertEquals(10, d.limit);
        ReadTools.EventsArgs a = ReadTools.eventsArgs(new JSONObject()
                .put("since", "2026-10-11T10:45:00+05:30").put("limit", 20), IST);
        assertEquals(Long.valueOf(1791695700000L), a.since);
        assertEquals(20, a.limit);

        invalid(new JSONObject().put("limit", 0));
        invalid(new JSONObject().put("limit", 21));
        invalid(new JSONObject().put("limit", 2.5));
        invalid(new JSONObject().put("limit", "5"));
        invalid(new JSONObject().put("since", "last tuesday"));
        invalid(new JSONObject().put("since", 1791695700000L));
        invalid(new JSONObject().put("since", "2026-10-11T10:45:00+05:30 and then some more text"));
    }

    private static void invalid(JSONObject args) {
        try {
            ReadTools.eventsArgs(args, IST);
            fail("accepted " + args);
        } catch (McpArgs.Invalid expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
    }

    private static ReadMap.Sentry parked() {
        ReadMap.Sentry s = new ReadMap.Sentry();
        s.enabled = true;
        s.carOff = Boolean.TRUE;
        return s;
    }

    @Test
    public void sentryArmedWithLastEvent() throws Exception {
        ReadMap.Sentry s = parked();
        s.pipelineRunning = true;
        s.surveillanceMode = true;
        s.sentryActive = true;
        s.recording = true;
        s.lastEvent = rows().get(0);
        s.eventsToday = 4L;
        JSONObject o = ReadMap.sentryStatus(s, IST);
        assertTrue(o.getBoolean("enabled"));
        assertTrue(o.getBoolean("armed"));
        assertEquals("armed", o.getString("state"));
        assertEquals("arm_when_locked", o.getString("mode"));
        assertTrue(o.getBoolean("recordingNow"));
        assertFalse(o.has("notArmedReason"));
        JSONObject last = o.getJSONObject("lastEvent");
        assertEquals("a1", last.getString("id"));
        assertEquals("sentry", last.getString("kind"));
        assertEquals("2026-10-11T10:35:31+05:30", last.getString("time"));
        assertEquals(3, last.length());
        assertEquals(4, o.getInt("eventsToday"));
    }

    @Test
    public void notArmedReasonsInPriorityOrder() throws Exception {
        ReadMap.Sentry off = parked();
        off.enabled = false;
        off.inSafeZone = true;
        assertState("off", off);

        ReadMap.Sentry carOn = parked();
        carOn.carOff = Boolean.FALSE;
        carOn.inSafeZone = true;
        assertState("car_on", carOn);

        ReadMap.Sentry low = parked();
        low.lowBatteryCutoff = true;
        low.vehicleOnOnly = true; // the cutoff latch also reads as "Vehicle ON only"
        assertState("low_battery", low);

        ReadMap.Sentry onOnly = parked();
        onOnly.vehicleOnOnly = true;
        assertState("vehicle_on_only", onOnly);

        ReadMap.Sentry blocked = parked();
        blocked.parkedBlocked = true;
        assertState("not_available_parked", blocked);

        ReadMap.Sentry zone = parked();
        zone.inSafeZone = true;
        zone.safeZoneName = "Home";
        JSONObject z = ReadMap.sentryStatus(zone, IST);
        assertEquals("safe_zone", z.getString("state"));
        assertEquals("Home", z.optString("safeZone"));
        assertTrue(z.optString("notArmedReason").contains("Home"));
        assertFalse(z.optBoolean("armed", true));

        ReadMap.Sentry sched = parked();
        sched.outsideSchedule = true;
        assertState("outside_schedule", sched);

        ReadMap.Sentry down = parked();
        down.intent = true;
        assertState("camera_not_running", down);

        ReadMap.Sentry weak12v = parked();
        weak12v.battery12vLow = true;
        weak12v.intent = true;
        assertState("low_battery", weak12v);
        assertTrue(ReadMap.sentryStatus(weak12v, IST).optString("notArmedReason").contains("12 V"));

        ReadMap.Sentry armedWeak = parked();
        armedWeak.battery12vLow = true;
        armedWeak.pipelineRunning = true;
        armedWeak.surveillanceMode = true;
        armedWeak.sentryActive = true;
        assertEquals("still armed is the truth", "armed", ReadMap.sentryStatus(armedWeak, IST).optString("state"));

        assertState("waiting_for_lock", parked());

        ReadMap.Sentry lockedCar = parked();
        lockedCar.locked = Boolean.TRUE;
        assertState("arming", lockedCar);
        assertTrue(ReadMap.sentryStatus(lockedCar, IST).optString("notArmedReason").contains("locked"));

        ReadMap.Sentry unlockedCar = parked();
        unlockedCar.locked = Boolean.FALSE;
        assertState("waiting_for_lock", unlockedCar);
        assertTrue(ReadMap.sentryStatus(unlockedCar, IST).optString("notArmedReason").contains("unlocked now"));
        assertFalse("unknown lock state claims nothing",
                ReadMap.sentryStatus(parked(), IST).optString("notArmedReason").contains("unlocked"));

        ReadMap.Sentry power = parked();
        power.armMode = "power";
        JSONObject p = ReadMap.sentryStatus(power, IST);
        assertEquals("arming", p.optString("state"));
        assertEquals("arm_when_switched_off", p.optString("mode"));

        ReadMap.Sentry unknownCar = parked();
        unknownCar.carOff = null;
        assertState("waiting_for_lock", unknownCar);
    }

    private static void assertState(String state, ReadMap.Sentry s) {
        JSONObject o = ReadMap.sentryStatus(s, IST);
        assertEquals(state, o.optString("state"));
        assertFalse(o.optBoolean("armed", true));
        assertTrue(o.optString("notArmedReason").length() > 10);
        assertFalse(o.has("recordingNow"));
    }
}
