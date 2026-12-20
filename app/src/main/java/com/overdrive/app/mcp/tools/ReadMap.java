package com.overdrive.app.mcp.tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Pure mapping for the Sentry, recording, notification, automation, trip and health tools.
 * Inputs are the daemon's own rows and plain holders; outputs are the structured tool results.
 * No Android or daemon types, so every rule here is JVM-tested.
 */
final class ReadMap {

    static final String KIND_SENTRY = "sentry";
    static final String KIND_PROXIMITY = "proximity";

    private ReadMap() {}

    // ==================== selection ====================

    /** A newest-first page and whether more rows matched. */
    static final class Page {
        final List<JSONObject> rows;
        final boolean more;

        Page(List<JSONObject> rows, boolean more) {
            this.rows = rows;
            this.more = more;
        }
    }

    /** Rows with {@code tsKey >= fromMs} (and a real time), newest first, at most {@code limit}. */
    static Page newest(List<JSONObject> in, String tsKey, long fromMs, int limit) {
        List<JSONObject> kept = new ArrayList<>();
        if (in != null) {
            for (JSONObject r : in) {
                if (r != null && r.optLong(tsKey, 0L) >= fromMs && r.optLong(tsKey, 0L) > 0L) kept.add(r);
            }
        }
        kept.sort(Comparator.comparingLong((JSONObject r) -> r.optLong(tsKey, 0L)).reversed());
        boolean more = kept.size() > limit;
        return new Page(more ? new ArrayList<>(kept.subList(0, limit)) : kept, more);
    }

    // ==================== Sentry ====================

    /** What the daemon knows about Sentry right now. */
    static final class Sentry {
        /** The owner's Sentry switch. */
        boolean enabled;
        /** "lock" (arms when the car is locked) or "power" (arms when it is switched off). */
        String armMode = "lock";
        /** TRUE switched off, FALSE on, null not known yet. */
        Boolean carOff;
        /** The low-battery cutoff ended Sentry for this park. */
        boolean lowBatteryCutoff;
        /** The 12 V battery reads LOW: the car's own protection stops Sentry then. */
        boolean battery12vLow;
        /** "Vehicle ON only": nothing runs after the car is switched off. */
        boolean vehicleOnOnly;
        /** BYD100F: Sentry while parked needs the owner's opt-in. */
        boolean parkedBlocked;
        boolean inSafeZone;
        String safeZoneName;
        boolean outsideSchedule;
        boolean pipelineRunning;
        /** The daemon means Sentry to be on for this park. */
        boolean intent;
        /** The car's last definite lock reading: TRUE locked, FALSE unlocked, null unknown. */
        Boolean locked;
        boolean surveillanceMode;
        boolean sentryActive;
        boolean recording;
        /** The newest Sentry event row, or null. */
        JSONObject lastEvent;
        /** Sentry and Proximity events today, or null when the index is down. */
        Long eventsToday;
    }

    static JSONObject sentryStatus(Sentry s, ZoneId zone) {
        JSONObject out = new JSONObject();
        String state;
        String reason;
        String zoneName = ReadVehicleMap.placeName(s.safeZoneName);
        if (!s.enabled) {
            state = "off";
            reason = "Sentry is switched off in OverDrive.";
        } else if (Boolean.FALSE.equals(s.carOff)) {
            state = "car_on";
            reason = "The car is switched on. Sentry watches only while it is switched off.";
        } else if (s.lowBatteryCutoff) {
            state = "low_battery";
            reason = "Sentry stopped for the rest of this park: the battery reached the low-battery cutoff.";
        } else if (s.vehicleOnOnly) {
            state = "vehicle_on_only";
            reason = "OverDrive is set to run only while the car is on, so Sentry doesn't run while it is parked.";
        } else if (s.parkedBlocked) {
            state = "not_available_parked";
            reason = "On this car Sentry while parked is off until the owner turns it on in OverDrive's Sentry settings.";
        } else if (s.inSafeZone) {
            state = "safe_zone";
            reason = zoneName != null
                    ? "The car is in the safe zone \"" + zoneName + "\", where Sentry stays off."
                    : "The car is in a safe zone, where Sentry stays off.";
        } else if (s.outsideSchedule) {
            state = "outside_schedule";
            reason = "Sentry is outside its schedule right now.";
        } else if (s.pipelineRunning && s.surveillanceMode && s.sentryActive) {
            state = "armed";
            reason = null;
        } else if (s.battery12vLow) {
            state = "low_battery";
            reason = "Sentry stops while the car's 12 V battery is low, to protect it.";
        } else if (!s.pipelineRunning && s.intent) {
            state = "camera_not_running";
            reason = "Sentry should be watching but the cameras are not running.";
        } else if ("power".equals(s.armMode)) {
            state = "arming";
            reason = "Sentry is starting.";
        } else if (Boolean.TRUE.equals(s.locked)) {
            state = "arming";
            reason = "The car is locked and Sentry is starting.";
        } else {
            state = "waiting_for_lock";
            reason = Boolean.FALSE.equals(s.locked)
                    ? "Sentry arms when the car is locked, and it is unlocked now."
                    : "Sentry arms when the car is locked.";
        }
        ReadFormat.put(out, "enabled", s.enabled);
        ReadFormat.put(out, "armed", "armed".equals(state));
        ReadFormat.put(out, "state", state);
        ReadFormat.put(out, "mode", "power".equals(s.armMode) ? "arm_when_switched_off" : "arm_when_locked");
        if (reason != null) ReadFormat.put(out, "notArmedReason", reason);
        if ("safe_zone".equals(state) && zoneName != null) ReadFormat.put(out, "safeZone", zoneName);
        if ("armed".equals(state)) ReadFormat.put(out, "recordingNow", s.recording);
        if (s.lastEvent != null) {
            JSONObject e = event(s.lastEvent, zone);
            if (e != null) {
                JSONObject last = new JSONObject();
                ReadFormat.put(last, "id", e.opt("id"));
                ReadFormat.put(last, "time", e.opt("time"));
                ReadFormat.put(last, "kind", e.opt("kind"));
                ReadFormat.put(out, "lastEvent", last);
            }
        }
        if (s.eventsToday != null) ReadFormat.put(out, "eventsToday", s.eventsToday);
        return out;
    }

    /** "sentry" / "proximity" from the index row type, else null (not a Sentry event). */
    static String kindOf(String type) {
        if (KIND_SENTRY.equals(type)) return KIND_SENTRY;
        if (KIND_PROXIMITY.equals(type)) return KIND_PROXIMITY;
        return null;
    }

    /**
     * One recordings-index row (Events mode) as an event: {id, time, kind, camera, durationSec,
     * hasSnapshot, videoAvailable, detected, severity, place}. No paths, URLs or coordinates. Null when the row
     * is not a Sentry or Proximity event.
     */
    static JSONObject event(JSONObject row, ZoneId zone) {
        if (row == null) return null;
        String kind = kindOf(row.optString("type", ""));
        String id = row.optString("id", "");
        long ts = row.optLong("timestamp", 0L);
        if (kind == null || id.isEmpty() || ts <= 0L) return null;
        JSONObject e = new JSONObject();
        ReadFormat.put(e, "id", id);
        ReadFormat.put(e, "time", ReadFormat.iso(ts, zone));
        ReadFormat.put(e, "kind", kind);
        JSONArray cams = row.optJSONArray("cameras");
        List<String> cameras = new ArrayList<>();
        for (int i = 0; cams != null && i < cams.length(); i++) {
            String c = cams.optString(i, "").toLowerCase(Locale.ROOT);
            if (c.equals("front") || c.equals("rear") || c.equals("left") || c.equals("right")) cameras.add(c);
        }
        cameras = ReadFormat.distinct(cameras);
        if (!cameras.isEmpty()) {
            ReadFormat.put(e, "camera", cameras.get(0));
            if (cameras.size() > 1) ReadFormat.put(e, "cameras", new JSONArray(cameras));
        }
        long start = row.optLong("eventStart", row.optLong("start", 0L));
        long end = row.optLong("eventEnd", row.optLong("end", 0L));
        if (start > 0L && end > start && end - start < 6L * 3600_000L) {
            ReadFormat.put(e, "durationSec", Math.round((end - start) / 1000.0));
        }
        // hasSnapshot: the event's own detection still is stored (what get_event_snapshot sends first).
        // Without one, get_event_snapshot cuts a frame from the video while that is still on the car.
        boolean video = row.optBoolean("available", false);
        ReadFormat.put(e, "hasSnapshot", video && !row.optString("heroThumbnailName", "").isEmpty());
        ReadFormat.put(e, "videoAvailable", video);
        List<String> detected = new ArrayList<>();
        if (row.optInt("personCount", 0) > 0) detected.add("person");
        if (row.optInt("vehicleCount", 0) > 0) detected.add("vehicle");
        if (row.optInt("bikeCount", 0) > 0) detected.add("bike");
        if (row.optInt("animalCount", 0) > 0) detected.add("animal");
        JSONArray actors = row.optJSONArray("actors");
        for (int i = 0; actors != null && i < actors.length(); i++) {
            JSONObject a = actors.optJSONObject(i);
            String c = a == null ? "" : a.optString("class", "").toLowerCase(Locale.ROOT);
            if (c.matches("[a-z_]{1,24}")) detected.add(c);
        }
        detected = ReadFormat.distinct(detected);
        if (!detected.isEmpty()) ReadFormat.put(e, "detected", new JSONArray(detected));
        String sev = row.optString("peakSeverity", "").toLowerCase(Locale.ROOT);
        if (sev.matches("[a-z_]{1,16}")) ReadFormat.put(e, "severity", sev);
        JSONObject place = row.optJSONObject("place");
        String where = place == null ? null : ReadFormat.text(place.optString("short", null), 60);
        if (where != null) ReadFormat.put(e, "place", where);
        return e;
    }

    /** list_sentry_events result from index rows (already narrowed by time in the query). */
    static JSONObject events(List<JSONObject> rows, long fromMs, int limit, ZoneId zone) {
        List<JSONObject> mapped = new ArrayList<>();
        if (rows != null) {
            for (JSONObject r : rows) {
                if (r != null && kindOf(r.optString("type", "")) != null) mapped.add(r);
            }
        }
        Page page = newest(mapped, "timestamp", fromMs, limit);
        JSONArray list = new JSONArray();
        for (JSONObject r : page.rows) {
            JSONObject e = event(r, zone);
            if (e != null) list.put(e);
        }
        JSONObject out = new JSONObject();
        ReadFormat.put(out, "events", list);
        ReadFormat.put(out, "count", list.length());
        ReadFormat.put(out, "more", page.more);
        return out;
    }

    // ==================== recording ====================

    static final class Recording {
        /** RecordingModeManager mode name (NONE, CONTINUOUS, DRIVE_MODE, PROXIMITY_GUARD), or null. */
        String dashcamMode;
        boolean modeActive;
        boolean wedged;
        boolean pipelineRecording;
        boolean surveillanceMode;
        boolean sentryEnabled;
        boolean sentryRecording;
        /** The windshield (OEM) camera's recorder, null when that camera isn't in use. */
        Boolean windshieldRecording;
        /** INTERNAL / SD_CARD / USB, or null. */
        String medium;
        long freeBytes = -1L;
        long totalBytes = -1L;
        boolean indexAvailable;
        boolean indexWarming;
        long dashcamClips, sentryClips, proximityClips, replayClips, clipsToday;
        long oldestMs, newestMs;
    }

    static JSONObject recording(Recording r, ZoneId zone) {
        JSONObject out = new JSONObject();
        JSONObject dash = new JSONObject();
        String mode = dashcamMode(r.dashcamMode);
        if (mode != null) {
            ReadFormat.put(dash, "mode", mode);
            boolean on = !"off".equals(mode);
            ReadFormat.put(dash, "on", on);
            if (on) {
                ReadFormat.put(dash, "active", r.modeActive);
                ReadFormat.put(dash, "recordingNow",
                        r.modeActive && r.pipelineRecording && !r.surveillanceMode);
                if (r.wedged) ReadFormat.put(dash, "fault", "Recording is on but nothing is being written.");
            }
        }
        ReadFormat.putObj(out, "dashcam", dash);
        JSONObject sentry = new JSONObject();
        ReadFormat.put(sentry, "on", r.sentryEnabled);
        ReadFormat.put(sentry, "recordingNow", r.sentryRecording);
        ReadFormat.put(out, "sentry", sentry);
        if (r.windshieldRecording != null) {
            JSONObject w = new JSONObject();
            ReadFormat.put(w, "recordingNow", r.windshieldRecording);
            ReadFormat.put(out, "windshieldCamera", w);
        }
        JSONObject storage = new JSONObject();
        if (r.medium != null) ReadFormat.put(storage, "medium", r.medium.toLowerCase(Locale.ROOT));
        if (r.totalBytes > 0 && r.freeBytes >= 0) {
            ReadFormat.putNum(storage, "freeGb", gb(r.freeBytes));
            ReadFormat.putNum(storage, "totalGb", gb(r.totalBytes));
        }
        ReadFormat.putObj(out, "storage", storage);
        if (r.indexAvailable) {
            JSONObject clips = new JSONObject();
            ReadFormat.put(clips, "count",
                    r.dashcamClips + r.sentryClips + r.proximityClips + r.replayClips);
            ReadFormat.put(clips, "dashcam", r.dashcamClips);
            ReadFormat.put(clips, "sentry", r.sentryClips);
            ReadFormat.put(clips, "proximity", r.proximityClips);
            ReadFormat.put(clips, "replay", r.replayClips);
            ReadFormat.put(clips, "today", r.clipsToday);
            ReadFormat.put(clips, "oldestAt", ReadFormat.iso(r.oldestMs, zone));
            ReadFormat.put(clips, "newestAt", ReadFormat.iso(r.newestMs, zone));
            if (r.indexWarming) ReadFormat.put(clips, "stillCounting", true);
            ReadFormat.put(out, "clips", clips);
        }
        return out;
    }

    static String dashcamMode(String mode) {
        if (mode == null) return null;
        switch (mode) {
            case "NONE": return "off";
            case "CONTINUOUS": return "continuous";
            case "DRIVE_MODE": return "while_driving";
            case "PROXIMITY_GUARD": return "proximity_guard";
            default: return null;
        }
    }

    static double gb(long bytes) {
        return ReadFormat.round1(bytes / 1_000_000_000.0);
    }

    // ==================== notifications ====================

    /** Severities at or above {@code min} (info < warn < critical). */
    static List<String> severitiesFrom(String min) {
        List<String> out = new ArrayList<>();
        if (min == null || "info".equals(min)) out.add("info");
        if (min == null || !"critical".equals(min)) out.add("warn");
        out.add("critical");
        return out;
    }

    /**
     * get_notifications result from NotificationStore rows ({id, ts, category, severity, title,
     * body, url?, data?}). Only {id, time, category, severity, title, body} leave the car: never
     * the click URL or the data blob, and links inside the text are replaced.
     */
    static JSONObject notifications(List<JSONObject> rows, long fromMs, String minSeverity,
                                    int limit, ZoneId zone) {
        List<String> allowed = severitiesFrom(minSeverity);
        List<JSONObject> kept = new ArrayList<>();
        if (rows != null) {
            for (JSONObject r : rows) {
                if (r != null && allowed.contains(r.optString("severity", ""))) kept.add(r);
            }
        }
        Page page = newest(kept, "ts", fromMs, limit);
        JSONArray list = new JSONArray();
        for (JSONObject r : page.rows) {
            JSONObject n = new JSONObject();
            ReadFormat.put(n, "id", r.optLong("id", 0L));
            ReadFormat.put(n, "time", ReadFormat.iso(r.optLong("ts", 0L), zone));
            String category = r.optString("category", "");
            if (category.matches("[A-Za-z0-9_.\\-]{1,64}")) ReadFormat.put(n, "category", category);
            ReadFormat.put(n, "severity", r.optString("severity", ""));
            ReadFormat.put(n, "title", ReadFormat.text(r.optString("title", null), 120));
            ReadFormat.put(n, "body", ReadFormat.text(r.optString("body", null), 400));
            list.put(n);
        }
        JSONObject out = new JSONObject();
        ReadFormat.put(out, "notifications", list);
        ReadFormat.put(out, "count", list.length());
        ReadFormat.put(out, "more", page.more);
        return out;
    }

    // ==================== automations ====================

    static final int MAX_AUTOMATIONS = 100;

    /**
     * get_automations result.
     *
     * @param picker   Automations.listForPicker: [{id, name}] with display names
     * @param stored   Automations.toJson: {id: {triggers:[{type,…}], disabled, manualOnly, triggerCount, lastTriggered}}
     * @param triggerLabel trigger type → English label (null for unknown)
     * @param agentCanRun id → whether run_automation accepts it (null, false or a failure = false)
     */
    static JSONObject automations(JSONArray picker, JSONObject stored,
                                  Function<String, String> triggerLabel, Predicate<String> agentCanRun,
                                  boolean paused, ZoneId zone) {
        JSONArray list = new JSONArray();
        int total = 0;
        for (int i = 0; picker != null && i < picker.length(); i++) {
            JSONObject item = picker.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id", "");
            if (id.isEmpty()) continue;
            total++;
            if (list.length() >= MAX_AUTOMATIONS) continue;
            JSONObject a = stored == null ? null : stored.optJSONObject(id);
            String mode = automationMode(a);
            JSONObject o = new JSONObject();
            ReadFormat.put(o, "id", id);
            ReadFormat.put(o, "name", ReadFormat.text(item.optString("name", null), ControlLogic.LISTED_NAME_MAX));
            ReadFormat.put(o, "enabled", !"disabled".equals(mode));
            ReadFormat.put(o, "mode", mode);
            ReadFormat.put(o, "agentCanRun", test(agentCanRun, id));
            ReadFormat.put(o, "trigger", triggerSummary(a, mode, triggerLabel));
            if (a != null && a.optLong("triggerCount", 0L) > 0L) {
                ReadFormat.put(o, "runCount", a.optLong("triggerCount", 0L));
                ReadFormat.put(o, "lastRunAt", ReadFormat.iso(a.optLong("lastTriggered", 0L), zone));
            }
            list.put(o);
        }
        JSONObject out = new JSONObject();
        ReadFormat.put(out, "automations", list);
        ReadFormat.put(out, "count", total);
        if (total > list.length()) ReadFormat.put(out, "more", true);
        if (paused) {
            ReadFormat.put(out, "paused", true);
            ReadFormat.put(out, "pausedReason", "Service Mode is on: automations are paused on the car.");
        }
        return out;
    }

    /** Fail closed: no policy, a refusal or a failure all read as "can't run". */
    private static boolean test(Predicate<String> p, String id) {
        try {
            return p != null && p.test(id);
        } catch (Throwable t) {
            return false;
        }
    }

    /** As GenAiAction: automatic unless disabled; disabled + manualOnly = manual. */
    static String automationMode(JSONObject a) {
        if (a == null) return "disabled";
        if (!a.optBoolean("disabled", false)) return "automatic";
        return a.optBoolean("manualOnly", false) ? "manual" : "disabled";
    }

    /** "When: Gear, Time of day" from the trigger types; "Run on request" for manual ones. */
    static String triggerSummary(JSONObject a, String mode, Function<String, String> label) {
        if ("manual".equals(mode)) return "Run on request only";
        List<String> names = new ArrayList<>();
        JSONArray triggers = a == null ? null : a.optJSONArray("triggers");
        for (int i = 0; triggers != null && i < triggers.length(); i++) {
            JSONObject t = triggers.optJSONObject(i);
            String type = t == null ? "" : t.optString("type", "");
            if (type.isEmpty()) continue;
            String l = label == null ? null : label.apply(type);
            String shown = ReadFormat.text(l != null && !l.isEmpty() && !l.equals(type) ? l : type, 40);
            if (shown != null) names.add(shown);
        }
        names = ReadFormat.distinct(names);
        if (names.isEmpty()) return null;
        return ReadFormat.text("When: " + String.join(", ", names), 160);
    }

    // ==================== trips ====================

    static final class Trip {
        long startMs, endMs;
        double distanceKm;
        int durationSec;
        /** Resolved energy (kWh), 0 when unknown. */
        double energyKwh;
        /** kWh per km, 0 when unknown. */
        double kwhPerKm;
        double avgSpeedKmh;
        double socStart, socEnd;
        double fuelLitres;
        double startLat = Double.NaN, startLon = Double.NaN, endLat = Double.NaN, endLon = Double.NaN;
    }

    static JSONObject trip(Trip t, List<ReadVehicleMap.Place> places, ZoneId zone) {
        JSONObject o = new JSONObject();
        ReadFormat.put(o, "start", ReadFormat.iso(t.startMs, zone));
        ReadFormat.put(o, "end", ReadFormat.iso(t.endMs, zone));
        if (t.distanceKm >= 0 && t.distanceKm < 10_000) {
            ReadFormat.putNum(o, "distanceKm", ReadFormat.round1(t.distanceKm));
        }
        if (t.durationSec > 0) ReadFormat.put(o, "durationMin", Math.round(t.durationSec / 60.0));
        if (t.energyKwh > 0 && t.energyKwh < 500) {
            ReadFormat.putNum(o, "energyKwh", ReadFormat.round2(t.energyKwh));
        }
        if (t.kwhPerKm > 0 && t.kwhPerKm < 2) {
            ReadFormat.putNum(o, "efficiencyKwhPer100Km", ReadFormat.round1(t.kwhPerKm * 100.0));
        }
        if (t.avgSpeedKmh > 0 && t.avgSpeedKmh < 300) {
            ReadFormat.putNum(o, "avgSpeedKmh", ReadFormat.round1(t.avgSpeedKmh));
        }
        if (t.socStart > 0 && t.socStart <= 100 && t.socEnd > 0 && t.socEnd <= 100) {
            ReadFormat.putNum(o, "batteryStartPercent", ReadFormat.round1(t.socStart));
            ReadFormat.putNum(o, "batteryEndPercent", ReadFormat.round1(t.socEnd));
        }
        if (t.fuelLitres > 0 && t.fuelLitres < 200) {
            ReadFormat.putNum(o, "fuelLitres", ReadFormat.round2(t.fuelLitres));
        }
        ReadFormat.put(o, "from", ReadVehicleMap.placeNameNear(places, t.startLat, t.startLon));
        ReadFormat.put(o, "to", ReadVehicleMap.placeNameNear(places, t.endLat, t.endLon));
        return o;
    }

    static JSONObject trips(List<Trip> trips, List<ReadVehicleMap.Place> places, ZoneId zone) {
        JSONArray list = new JSONArray();
        if (trips != null) {
            for (Trip t : trips) {
                if (t != null && t.startMs > 0 && t.endMs >= t.startMs) list.put(trip(t, places, zone));
            }
        }
        JSONObject out = new JSONObject();
        ReadFormat.put(out, "trips", list);
        ReadFormat.put(out, "count", list.length());
        return out;
    }

    // ==================== health ====================

    static final class Health {
        String versionName;
        int versionCode;
        String channel;
        String versionLabel;
        long headUnitUptimeSec = -1L;
        long serviceUptimeSec = -1L;
        double cpuBusyPercent = Double.NaN;
        double cpuWindowSec = Double.NaN;
        double loadAvg1m = Double.NaN;
        int cores;
        long memTotalKb = -1L;
        long memAvailableKb = -1L;
        long heapUsedBytes = -1L;
        String recMedium;
        long recFreeBytes = -1L;
        long recTotalBytes = -1L;
        long dataFreeBytes = -1L;
        long dataTotalBytes = -1L;
        /** /api/daemons {tunnels:[{type, running, url?, state?}]}, or null when unread. */
        JSONObject daemons;
        String link;
        Boolean accOn;
        long vehicleDataAgeSec = -1L;
        long gpsFixAgeSec = -1L;
        boolean vehicleDataReady;
    }

    static JSONObject health(Health h, Function<String, Boolean> stableHost) {
        JSONObject out = new JSONObject();
        JSONObject app = new JSONObject();
        ReadFormat.put(app, "version", ReadFormat.text(h.versionName, 40));
        if (h.versionCode > 0) ReadFormat.put(app, "build", h.versionCode);
        ReadFormat.put(app, "channel", ReadFormat.text(h.channel, 24));
        String label = ReadFormat.text(h.versionLabel, 48);
        if (label != null && !label.equals(h.versionName)) ReadFormat.put(app, "installedRelease", label);
        ReadFormat.putObj(out, "app", app);

        JSONObject up = new JSONObject();
        if (h.headUnitUptimeSec >= 0) ReadFormat.put(up, "headUnitSec", h.headUnitUptimeSec);
        if (h.serviceUptimeSec >= 0) ReadFormat.put(up, "serviceSec", h.serviceUptimeSec);
        ReadFormat.putObj(out, "uptime", up);

        JSONObject cpu = new JSONObject();
        if (!Double.isNaN(h.cpuBusyPercent)) {
            ReadFormat.putNum(cpu, "busyPercent", Math.round(h.cpuBusyPercent));
            if (h.cpuWindowSec >= 0) ReadFormat.putNum(cpu, "windowSec", ReadFormat.round1(h.cpuWindowSec));
        }
        if (!Double.isNaN(h.loadAvg1m)) ReadFormat.putNum(cpu, "loadAvg1m", ReadFormat.round2(h.loadAvg1m));
        if (h.cores > 0) ReadFormat.put(cpu, "cores", h.cores);
        ReadFormat.putObj(out, "cpu", cpu);

        JSONObject mem = new JSONObject();
        if (h.memTotalKb > 0 && h.memAvailableKb >= 0 && h.memAvailableKb <= h.memTotalKb) {
            ReadFormat.put(mem, "totalMb", h.memTotalKb / 1024L);
            ReadFormat.put(mem, "availableMb", h.memAvailableKb / 1024L);
            ReadFormat.put(mem, "usedPercent",
                    Math.round(100.0 * (h.memTotalKb - h.memAvailableKb) / h.memTotalKb));
        }
        if (h.heapUsedBytes > 0) ReadFormat.put(mem, "serviceHeapMb", h.heapUsedBytes / (1024L * 1024L));
        ReadFormat.putObj(out, "memory", mem);

        JSONObject storage = new JSONObject();
        if (h.recTotalBytes > 0 && h.recFreeBytes >= 0) {
            JSONObject rec = new JSONObject();
            if (h.recMedium != null) ReadFormat.put(rec, "medium", h.recMedium.toLowerCase(Locale.ROOT));
            ReadFormat.putNum(rec, "freeGb", gb(h.recFreeBytes));
            ReadFormat.putNum(rec, "totalGb", gb(h.recTotalBytes));
            ReadFormat.put(storage, "recordings", rec);
        }
        if (h.dataTotalBytes > 0 && h.dataFreeBytes >= 0) {
            JSONObject in = new JSONObject();
            ReadFormat.putNum(in, "freeGb", gb(h.dataFreeBytes));
            ReadFormat.putNum(in, "totalGb", gb(h.dataTotalBytes));
            ReadFormat.put(storage, "internal", in);
        }
        ReadFormat.putObj(out, "storage", storage);

        JSONArray tunnels = tunnels(h.daemons, stableHost);
        if (tunnels != null) ReadFormat.put(out, "tunnels", tunnels);
        String link = h.link == null ? null : h.link.toLowerCase(Locale.ROOT);
        if (link != null && link.matches("[a-z]{1,16}")) ReadFormat.put(out, "connectedVia", link);

        JSONObject car = new JSONObject();
        if (h.accOn != null) ReadFormat.put(car, "on", h.accOn);
        ReadFormat.put(car, "vehicleDataReady", h.vehicleDataReady);
        if (h.vehicleDataAgeSec >= 0) ReadFormat.put(car, "vehicleDataAgeSec", h.vehicleDataAgeSec);
        if (h.gpsFixAgeSec >= 0) ReadFormat.put(car, "gpsFixAgeSec", h.gpsFixAgeSec);
        ReadFormat.put(out, "car", car);
        return out;
    }

    /**
     * [{kind, running, stable?}] from /api/daemons. Addresses never leave: a tunnel's URL is only
     * used here to ask whether its host is a fixed public host. Null when the table wasn't read.
     */
    static JSONArray tunnels(JSONObject daemons, Function<String, Boolean> stableHost) {
        JSONArray in = daemons == null ? null : daemons.optJSONArray("tunnels");
        if (in == null) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < in.length(); i++) {
            JSONObject t = in.optJSONObject(i);
            if (t == null) continue;
            String kind = t.optString("type", "");
            if (!kind.equals("zrok") && !kind.equals("cloudflared") && !kind.equals("tailscale")
                    && !kind.equals("wireguard")) {
                continue;
            }
            JSONObject o = new JSONObject();
            ReadFormat.put(o, "kind", kind);
            boolean running = t.optBoolean("running", false);
            ReadFormat.put(o, "running", running);
            String host = running ? httpsHost(t.optString("url", "")) : null;
            if (!kind.equals("wireguard") && running) {
                Boolean stable = host == null ? null : stableHost == null ? null : stableHost.apply(host);
                if (host == null && t.has("url")) stable = Boolean.FALSE;
                if (stable != null) ReadFormat.put(o, "stable", stable);
            }
            String state = t.optString("state", "");
            if (state.matches("[a-z_]{1,24}")) ReadFormat.put(o, "state", state);
            out.put(o);
        }
        return out;
    }

    /** The host of an https:// URL, else null (an http:// address is never a stable public host). */
    static String httpsHost(String url) {
        if (url == null || !url.startsWith("https://")) return null;
        String rest = url.substring("https://".length());
        int cut = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                cut = i;
                break;
            }
        }
        String host = rest.substring(0, cut);
        return host.isEmpty() ? null : host;
    }
}
