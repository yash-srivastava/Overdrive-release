package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** get_automations, list_trips, get_recording_status and get_health mapping, and the /proc parsers. */
public class ReadToolsMiscTest {

    private static final long NOW = 1791695731000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // ==================== automations ====================

    @Test
    public void automationsCarryModeTriggerAndRunStats() throws Exception {
        JSONArray picker = new JSONArray()
                .put(new JSONObject().put("id", "a1").put("name", "Morning pre-cool"))
                .put(new JSONObject().put("id", "a2").put("name", "Wash mode"))
                .put(new JSONObject().put("id", "a3").put("name", "Old rule"))
                .put(new JSONObject().put("id", "a4").put("name", "Orphan"));
        JSONObject stored = new JSONObject()
                .put("a1", new JSONObject().put("disabled", false)
                        .put("triggers", new JSONArray()
                                .put(new JSONObject().put("type", "gear"))
                                .put(new JSONObject().put("type", "time"))
                                .put(new JSONObject().put("type", "gear").put("variables", new JSONObject())))
                        .put("actions", new JSONArray().put(new JSONObject().put("type", "shell")
                                .put("command", "secret-command")))
                        .put("triggerCount", 3).put("lastTriggered", NOW - 3600_000L))
                .put("a2", new JSONObject().put("disabled", true).put("manualOnly", true))
                .put("a3", new JSONObject().put("disabled", true)
                        .put("triggers", new JSONArray().put(new JSONObject().put("type", "mysteryEvent"))));
        Function<String, String> label = type -> "gear".equals(type) ? "Gear"
                : "time".equals(type) ? "Time" : null;
        // As run_automation's policy would answer: only a1 is made of steps an agent may run.
        Predicate<String> canRun = "a1"::equals;
        JSONObject out = ReadMap.automations(picker, stored, label, canRun, false, IST);
        JSONArray list = out.getJSONArray("automations");
        assertEquals(4, list.length());
        assertEquals(4, out.getInt("count"));
        assertFalse(out.has("paused"));
        assertFalse(out.has("more"));

        JSONObject a1 = list.getJSONObject(0);
        assertEquals("a1", a1.getString("id"));
        assertEquals("Morning pre-cool", a1.getString("name"));
        assertTrue(a1.getBoolean("enabled"));
        assertEquals("automatic", a1.getString("mode"));
        assertEquals("When: Gear, Time", a1.getString("trigger"));
        assertEquals(3, a1.getLong("runCount"));
        assertEquals("2026-10-11T09:45:31+05:30", a1.getString("lastRunAt"));
        assertTrue(a1.getBoolean("agentCanRun"));

        JSONObject a2 = list.getJSONObject(1);
        assertEquals("manual", a2.getString("mode"));
        assertTrue("manual automations can still be run", a2.getBoolean("enabled"));
        assertEquals("Run on request only", a2.getString("trigger"));
        assertFalse(a2.has("runCount"));
        assertFalse("a manual automation the policy refuses", a2.getBoolean("agentCanRun"));

        JSONObject a3 = list.getJSONObject(2);
        assertEquals("disabled", a3.getString("mode"));
        assertFalse(a3.getBoolean("enabled"));
        assertEquals("unknown types show their id", "When: mysteryEvent", a3.getString("trigger"));

        JSONObject a4 = list.getJSONObject(3);
        assertEquals("disabled", a4.getString("mode"));
        assertFalse(a4.has("trigger"));
        for (int i = 0; i < list.length(); i++) {
            assertTrue("every entry says whether an agent may run it", list.getJSONObject(i).has("agentCanRun"));
        }

        assertFalse("never action details", out.toString().contains("secret-command"));
        assertFalse(out.toString().contains("shell"));

        JSONObject paused = ReadMap.automations(picker, stored, label, canRun, true, IST);
        assertTrue(paused.getBoolean("paused"));
        assertTrue(paused.getString("pausedReason").contains("Service Mode"));
    }

    @Test
    public void agentCanRunFailsClosed() throws Exception {
        JSONArray picker = new JSONArray()
                .put(new JSONObject().put("id", "a1").put("name", "One"))
                .put(new JSONObject().put("id", "a2").put("name", "Two"));
        JSONObject stored = new JSONObject()
                .put("a1", new JSONObject().put("disabled", false))
                .put("a2", new JSONObject().put("disabled", false));

        JSONArray none = ReadMap.automations(picker, stored, null, null, false, IST).getJSONArray("automations");
        assertFalse("no policy: nothing is runnable", none.getJSONObject(0).getBoolean("agentCanRun"));
        assertFalse(none.getJSONObject(1).getBoolean("agentCanRun"));

        Predicate<String> broken = id -> {
            if ("a1".equals(id)) throw new IllegalStateException("action group store unreadable");
            return true;
        };
        JSONArray mixed = ReadMap.automations(picker, stored, null, broken, false, IST).getJSONArray("automations");
        assertFalse("a policy failure refuses that entry", mixed.getJSONObject(0).getBoolean("agentCanRun"));
        assertTrue("and only that entry", mixed.getJSONObject(1).getBoolean("agentCanRun"));
    }

    @Test
    public void automationsAreBounded() throws Exception {
        JSONArray picker = new JSONArray();
        for (int i = 0; i < ReadMap.MAX_AUTOMATIONS + 5; i++) {
            picker.put(new JSONObject().put("id", "id" + i).put("name", "Rule " + i));
        }
        JSONObject out = ReadMap.automations(picker, new JSONObject(), null, null, false, IST);
        assertEquals(ReadMap.MAX_AUTOMATIONS, out.getJSONArray("automations").length());
        assertEquals(ReadMap.MAX_AUTOMATIONS + 5, out.getInt("count"));
        assertTrue(out.getBoolean("more"));
    }

    // ==================== trips ====================

    @Test
    public void tripsMapUnitsAndSavedPlaceNames() throws Exception {
        double homeLat = 12.9716;
        double homeLon = 77.5946;
        List<ReadVehicleMap.Place> places = Collections.singletonList(
                new ReadVehicleMap.Place("Home", "home", homeLat, homeLon));
        ReadMap.Trip t = new ReadMap.Trip();
        t.startMs = NOW - 3600_000L;
        t.endMs = NOW - 1800_000L;
        t.distanceKm = 23.456;
        t.durationSec = 1790;
        t.energyKwh = 3.567;
        t.kwhPerKm = 0.152;
        t.avgSpeedKmh = 47.2;
        t.socStart = 80;
        t.socEnd = 74.5;
        t.startLat = homeLat + 0.0005; // ~55 m
        t.startLon = homeLon;
        t.endLat = 13.0;
        t.endLon = 77.6;
        ReadMap.Trip bad = new ReadMap.Trip();
        bad.startMs = NOW;
        bad.endMs = NOW - 1;

        JSONObject out = ReadMap.trips(Arrays.asList(t, bad, null), places, IST);
        assertEquals(1, out.getInt("count"));
        JSONObject o = out.getJSONArray("trips").getJSONObject(0);
        assertEquals("2026-10-11T09:45:31+05:30", o.getString("start"));
        assertEquals("2026-10-11T10:15:31+05:30", o.getString("end"));
        assertEquals(23.5, o.getDouble("distanceKm"), 1e-9);
        assertEquals(30, o.getInt("durationMin"));
        assertEquals(3.57, o.getDouble("energyKwh"), 1e-9);
        assertEquals(15.2, o.getDouble("efficiencyKwhPer100Km"), 1e-9);
        assertEquals(47.2, o.getDouble("avgSpeedKmh"), 1e-9);
        assertEquals(80, o.getInt("batteryStartPercent"));
        assertEquals(74.5, o.getDouble("batteryEndPercent"), 1e-9);
        assertEquals("Home", o.getString("from"));
        assertFalse(o.has("to"));
        assertFalse(o.has("fuelLitres"));
        assertFalse("never coordinates", o.toString().contains("12.97"));
    }

    @Test
    public void tripWithoutMeasurementsLeavesThemOut() throws Exception {
        ReadMap.Trip t = new ReadMap.Trip();
        t.startMs = NOW - 600_000L;
        t.endMs = NOW;
        t.fuelLitres = 1.234;
        JSONObject o = ReadMap.trip(t, null, IST);
        assertFalse(o.has("energyKwh"));
        assertFalse(o.has("efficiencyKwhPer100Km"));
        assertFalse(o.has("durationMin"));
        assertFalse(o.has("batteryStartPercent"));
        assertFalse(o.has("from"));
        assertEquals(1.23, o.getDouble("fuelLitres"), 1e-9);
        assertEquals(0, o.getInt("distanceKm"));
    }

    // ==================== recording ====================

    @Test
    public void recordingStatusMapsModesStorageAndClips() throws Exception {
        ReadMap.Recording r = new ReadMap.Recording();
        r.dashcamMode = "CONTINUOUS";
        r.modeActive = true;
        r.pipelineRecording = true;
        r.sentryEnabled = true;
        r.windshieldRecording = Boolean.FALSE;
        r.medium = "SD_CARD";
        r.freeBytes = 12_345_678_901L;
        r.totalBytes = 63_864_569_856L;
        r.indexAvailable = true;
        r.dashcamClips = 1000;
        r.sentryClips = 200;
        r.proximityClips = 30;
        r.replayClips = 4;
        r.clipsToday = 12;
        r.oldestMs = NOW - 86_400_000L * 30;
        r.newestMs = NOW - 60_000L;
        JSONObject o = ReadMap.recording(r, IST);
        JSONObject dash = o.getJSONObject("dashcam");
        assertEquals("continuous", dash.getString("mode"));
        assertTrue(dash.getBoolean("on"));
        assertTrue(dash.getBoolean("recordingNow"));
        assertFalse(dash.has("fault"));
        assertTrue(o.getJSONObject("sentry").getBoolean("on"));
        assertFalse(o.getJSONObject("sentry").getBoolean("recordingNow"));
        assertFalse(o.getJSONObject("windshieldCamera").getBoolean("recordingNow"));
        JSONObject st = o.getJSONObject("storage");
        assertEquals("sd_card", st.getString("medium"));
        assertEquals(12.3, st.getDouble("freeGb"), 1e-9);
        assertEquals(63.9, st.getDouble("totalGb"), 1e-9);
        JSONObject clips = o.getJSONObject("clips");
        assertEquals(1234, clips.getLong("count"));
        assertEquals(200, clips.getLong("sentry"));
        assertEquals(12, clips.getLong("today"));
        assertEquals("2026-09-11T10:45:31+05:30", clips.getString("oldestAt"));
        assertEquals("2026-10-11T10:44:31+05:30", clips.getString("newestAt"));
        assertFalse(clips.has("stillCounting"));
    }

    @Test
    public void recordingWithoutIndexOrModeLeavesThemOut() throws Exception {
        ReadMap.Recording r = new ReadMap.Recording();
        r.dashcamMode = "NONE";
        r.wedged = true;
        JSONObject o = ReadMap.recording(r, IST);
        assertEquals("off", o.getJSONObject("dashcam").getString("mode"));
        assertFalse(o.getJSONObject("dashcam").getBoolean("on"));
        assertFalse(o.getJSONObject("dashcam").has("fault"));
        assertFalse(o.has("clips"));
        assertFalse(o.has("storage"));
        assertFalse(o.has("windshieldCamera"));

        ReadMap.Recording surveillance = new ReadMap.Recording();
        surveillance.dashcamMode = "DRIVE_MODE";
        surveillance.modeActive = true;
        surveillance.pipelineRecording = true;
        surveillance.surveillanceMode = true;
        surveillance.wedged = true;
        JSONObject d = ReadMap.recording(surveillance, IST).getJSONObject("dashcam");
        assertEquals("while_driving", d.getString("mode"));
        assertFalse("a Sentry recording isn't the dashcam", d.getBoolean("recordingNow"));
        assertTrue(d.has("fault"));
        assertNull(ReadMap.dashcamMode("SOMETHING_NEW"));
    }

    // ==================== health ====================

    @Test
    public void healthNeverCarriesTunnelAddresses() throws Exception {
        ReadMap.Health h = new ReadMap.Health();
        h.versionName = "72.2";
        h.versionCode = 247;
        h.channel = "alpha";
        h.versionLabel = "v72.2";
        h.headUnitUptimeSec = 7200;
        h.serviceUptimeSec = 3600;
        h.cpuBusyPercent = 37.4;
        h.cpuWindowSec = 0.21;
        h.loadAvg1m = 2.346;
        h.cores = 8;
        h.memTotalKb = 3_900_000;
        h.memAvailableKb = 1_300_000;
        h.heapUsedBytes = 64L * 1024 * 1024;
        h.recMedium = "INTERNAL";
        h.recFreeBytes = 10_000_000_000L;
        h.recTotalBytes = 50_000_000_000L;
        h.link = "zrok";
        h.accOn = Boolean.FALSE;
        h.vehicleDataReady = true;
        h.vehicleDataAgeSec = 40;
        h.gpsFixAgeSec = 5;
        h.daemons = new JSONObject().put("tunnels", new JSONArray()
                .put(new JSONObject().put("type", "zrok").put("running", true)
                        .put("url", "https://myreservedcar.share.zrok.io"))
                .put(new JSONObject().put("type", "cloudflared").put("running", true)
                        .put("url", "https://quick-words-here.trycloudflare.com"))
                .put(new JSONObject().put("type", "tailscale").put("running", true)
                        .put("url", "http://100.64.0.7:8080"))
                .put(new JSONObject().put("type", "wireguard").put("running", true).put("state", "connected")
                        .put("url", "http://10.0.0.2:8080"))
                .put(new JSONObject().put("type", "zrok").put("running", false))
                .put(new JSONObject().put("type", "somethingelse").put("running", true)));
        Function<String, Boolean> stable = host -> host.endsWith(".share.zrok.io") ? Boolean.TRUE
                : host.endsWith(".trycloudflare.com") ? Boolean.FALSE : null;
        JSONObject o = ReadMap.health(h, stable);

        JSONObject app = o.getJSONObject("app");
        assertEquals("72.2", app.getString("version"));
        assertEquals(247, app.getInt("build"));
        assertEquals("alpha", app.getString("channel"));
        assertEquals("v72.2", app.getString("installedRelease"));
        assertEquals(7200, o.getJSONObject("uptime").getLong("headUnitSec"));
        assertEquals(3600, o.getJSONObject("uptime").getLong("serviceSec"));
        JSONObject cpu = o.getJSONObject("cpu");
        assertEquals(37, cpu.getInt("busyPercent"));
        assertEquals(0.2, cpu.getDouble("windowSec"), 1e-9);
        assertEquals(2.35, cpu.getDouble("loadAvg1m"), 1e-9);
        assertEquals(8, cpu.getInt("cores"));
        JSONObject mem = o.getJSONObject("memory");
        assertEquals(3808, mem.getLong("totalMb"));
        assertEquals(1269, mem.getLong("availableMb"));
        assertEquals(67, mem.getInt("usedPercent"));
        assertEquals(64, mem.getLong("serviceHeapMb"));
        JSONObject rec = o.getJSONObject("storage").getJSONObject("recordings");
        assertEquals("internal", rec.getString("medium"));
        assertEquals(10.0, rec.getDouble("freeGb"), 1e-9);

        JSONArray tunnels = o.getJSONArray("tunnels");
        assertEquals(5, tunnels.length());
        assertEquals("zrok", tunnels.getJSONObject(0).getString("kind"));
        assertTrue(tunnels.getJSONObject(0).getBoolean("stable"));
        assertFalse(tunnels.getJSONObject(1).getBoolean("stable"));
        assertFalse("an http:// address is never a stable public host",
                tunnels.getJSONObject(2).getBoolean("stable"));
        JSONObject wg = tunnels.getJSONObject(3);
        assertFalse(wg.has("stable"));
        assertEquals("connected", wg.getString("state"));
        assertFalse(tunnels.getJSONObject(4).getBoolean("running"));
        assertFalse(tunnels.getJSONObject(4).has("stable"));

        assertEquals("zrok", o.getString("connectedVia"));
        JSONObject car = o.getJSONObject("car");
        assertFalse(car.getBoolean("on"));
        assertTrue(car.getBoolean("vehicleDataReady"));
        assertEquals(40, car.getLong("vehicleDataAgeSec"));
        assertEquals(5, car.getLong("gpsFixAgeSec"));

        String text = o.toString();
        assertFalse(text.contains("http"));
        assertFalse(text.contains("myreservedcar"));
        assertFalse(text.contains("100.64"));
        assertFalse(text.contains("10.0.0.2"));
    }

    @Test
    public void healthWithoutReadingsStaysMinimal() throws Exception {
        JSONObject o = ReadMap.health(new ReadMap.Health(), null);
        assertFalse(o.has("app"));
        assertFalse(o.has("cpu"));
        assertFalse(o.has("memory"));
        assertFalse(o.has("storage"));
        assertFalse("tunnel table unread is not 'no tunnels'", o.has("tunnels"));
        assertFalse(o.getJSONObject("car").has("on"));

        JSONObject unknownHost = new JSONObject().put("tunnels", new JSONArray()
                .put(new JSONObject().put("type", "cloudflared").put("running", true)));
        JSONArray t = ReadMap.tunnels(unknownHost, host -> Boolean.TRUE);
        assertFalse("no address read yet: stable unknown", t.getJSONObject(0).has("stable"));
        assertEquals("a.b.c", ReadMap.httpsHost("https://a.b.c/path?q"));
        assertNull(ReadMap.httpsHost("http://a.b.c"));
        assertNull(ReadMap.httpsHost("https://"));
    }

    // ==================== /proc ====================

    @Test
    public void procParsers() {
        long[] a = ReadProc.cpuTicks("cpu  100 0 100 700 100 0 0 0 0 0\ncpu0 1 2 3 4\nintr 1 2 3\n");
        long[] b = ReadProc.cpuTicks("cpu  150 0 150 750 150 0 0 0 0 0\n");
        assertEquals(1000, a[0]);
        assertEquals(800, a[1]);
        assertEquals(50.0, ReadProc.busyPercent(a, b), 1e-9);
        assertTrue(Double.isNaN(ReadProc.busyPercent(a, a)));
        assertTrue(Double.isNaN(ReadProc.busyPercent(null, b)));
        assertNull(ReadProc.cpuTicks("cpu0 1 2 3 4\n"));
        assertNull(ReadProc.cpuTicks("cpu  x y z w\n"));

        long[] mem = ReadProc.memInfoKb("MemTotal:        3900000 kB\nMemFree:          200000 kB\n"
                + "MemAvailable:    1300000 kB\nCached:  900000 kB\n");
        assertEquals(3_900_000L, mem[0]);
        assertEquals(1_300_000L, mem[1]);
        long[] old = ReadProc.memInfoKb("MemTotal: 1000 kB\nMemFree: 100 kB\nCached: 300 kB\n");
        assertEquals(400L, old[1]);
        assertNull(ReadProc.memInfoKb("nothing here"));

        // comm may hold spaces and parentheses; field 22 (starttime) = 5000 ticks = 50 s after boot.
        String stat = "1234 (app_process (x) y) S 1 1234 0 0 -1 4194560 100 0 0 0 10 5 0 0 20 0 30 0 5000 "
                + "123456 789 18446744073709551615";
        assertEquals(5000L, ReadProc.startTicks(stat));
        assertEquals(3550L, ReadProc.processUptimeSec(stat, "3600.50 7000.00\n"));
        assertEquals(-1L, ReadProc.startTicks("garbage"));
        assertEquals(-1L, ReadProc.processUptimeSec(stat, null));
        assertEquals(1.25, ReadProc.loadAvg1("1.25 0.90 0.70 2/1500 12345\n"), 1e-9);
        assertTrue(Double.isNaN(ReadProc.loadAvg1("")));
    }
}
