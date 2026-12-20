package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * The read-only tools: what the car reports, never a change to it. Each answers from state the
 * daemon already holds (no network, nothing that wakes the car), leaves out what the car doesn't
 * report and never returns the VIN, tokens, URLs or file paths. Argument checks run before any
 * read, so a bad call costs nothing.
 */
public final class ReadTools {

    static final String GET_VEHICLE_STATUS = "get_vehicle_status";
    static final String GET_LOCATION = "get_location";
    static final String GET_SENTRY_STATUS = "get_sentry_status";
    static final String LIST_SENTRY_EVENTS = "list_sentry_events";
    static final String GET_RECORDING_STATUS = "get_recording_status";
    static final String GET_AUTOMATIONS = "get_automations";
    static final String GET_HEALTH = "get_health";
    static final String GET_NOTIFICATIONS = "get_notifications";
    static final String LIST_TRIPS = "list_trips";
    static final String LIST_SAVED_PLACES = "list_saved_places";

    static final int EVENTS_MAX = 20;
    static final int EVENTS_DEFAULT = 10;
    static final int NOTIFICATIONS_MAX = 50;
    static final int NOTIFICATIONS_DEFAULT = 20;
    static final int TRIPS_MAX = 10;
    static final int TRIPS_DEFAULT = 5;

    private static final Set<String> SEVERITIES = ReadFormat.keys("info", "warn", "critical");

    private static final String SINCE_HELP = "Only items newer than this ISO-8601 time, e.g. "
            + "2026-12-20T09:30:00+05:30. Pass back the newest time you have already seen.";

    private static final List<McpTool> ALL = Collections.unmodifiableList(Arrays.asList(
            new VehicleStatus(), new Location(), new SentryStatus(), new SentryEvents(),
            new RecordingStatus(), new AutomationsList(), new Health(), new Notifications(),
            new Trips(), new SavedPlaces()));

    private ReadTools() {}

    public static List<McpTool> all() {
        return ALL;
    }

    private static ZoneId zone() {
        return ZoneId.systemDefault();
    }

    private static McpToolResult unavailable(String message) {
        return McpToolResult.error(McpErrors.CAR_UNAVAILABLE, message);
    }

    /** Shared plumbing: fixed metadata, READ scope, unknown arguments refused before {@link #run}. */
    private abstract static class Tool implements McpTool {
        private final String name;
        private final String title;
        private final String description;
        private final JSONObject schema;
        private final Set<String> keys;

        Tool(String name, String title, String description, JSONObject schema, String... keys) {
            this.name = name;
            this.title = title;
            this.description = description;
            this.schema = schema;
            this.keys = ReadFormat.keys(keys);
        }

        @Override public String name() { return name; }
        @Override public String title() { return title; }
        @Override public String description() { return description; }
        @Override public JSONObject inputSchema() { return schema; }
        @Override public McpScope scope() { return McpScope.READ; }

        @Override
        public final McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            JSONObject a = args == null ? new JSONObject() : args;
            McpArgs.onlyKeys(a, keys);
            return run(a, ctx);
        }

        abstract McpToolResult run(JSONObject args, McpCallContext ctx) throws McpArgs.Invalid;
    }

    // ==================== get_vehicle_status ====================

    private static final class VehicleStatus extends Tool {
        VehicleStatus() {
            super(GET_VEHICLE_STATUS, "Vehicle status",
                    "Battery %, range, charging state, cabin and battery temperature, doors/windows, "
                            + "tyre pressures, speed, parked state. Use for 'how's my car / is it charged "
                            + "enough for X?' — compare range against the route distance you calculate and "
                            + "warn if it's tight. dataAgeSec says how old the readings are. Units: km, "
                            + "km/h, °C, kPa, kWh, V. Anything the car doesn't report is left out (never "
                            + "guessed); when a lock reading still needs confirming, locked is left out and "
                            + "lockUnconfirmed is true, so ask again in a minute.",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            JSONObject status = ReadSources.vehicleStatus(System.currentTimeMillis(), zone());
            if (status == null) {
                return unavailable("The car hasn't reported vehicle data yet (OverDrive is starting or "
                        + "the car's services aren't up). Try again in a minute.");
            }
            long age = status.optLong("dataAgeSec", -1L);
            return McpToolResult.ok(status).audit(age >= 0
                    ? "Read vehicle status (data " + age + " s old)" : "Read vehicle status");
        }
    }

    // ==================== get_location ====================

    private static final class Location extends Tool {
        Location() {
            super(GET_LOCATION, "Location",
                    "Last known location with timestamp. The timestamp matters: a parked, powered-down "
                            + "car reports where it was, not where it is. Returns lat/lon, fixTime and "
                            + "ageSec, speedKmh and headingDeg (course while moving, 0 = north; both only "
                            + "from a fresh fix), carOn, parkedSince "
                            + "when known, nearestSavedPlace when a saved place is within 200 m, and area (a "
                            + "locality name) when the car already has one. fromCache=true means the "
                            + "position was restored after OverDrive restarted and no new fix has come in "
                            + "yet; fixTime is then when it was last saved.",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            ReadVehicleMap.Fix fix = ReadSources.fix();
            if (fix == null) {
                return unavailable("The car has no GPS position yet. Try again once it has a fix.");
            }
            long now = System.currentTimeMillis();
            JSONObject out = ReadVehicleMap.location(fix, now, zone(), ReadSources.savedPlaces(),
                    ReadSources.parkedSinceMs(now), ReadSources.carOn(),
                    ReadSources.area(fix.lat, fix.lon));
            if (out == null) {
                return unavailable("The car has no GPS position yet. Try again once it has a fix.");
            }
            long age = out.optLong("ageSec", -1L);
            return McpToolResult.ok(out).audit(age >= 0
                    ? "Read location (fix " + age + " s old)" : "Read location");
        }
    }

    // ==================== get_sentry_status ====================

    private static final class SentryStatus extends Tool {
        SentryStatus() {
            super(GET_SENTRY_STATUS, "Sentry status",
                    "Sentry on/off, mode and the last event, plus why Sentry isn't armed when known "
                            + "(safe zone, low battery). state is one of armed, waiting_for_lock, arming, "
                            + "car_on, safe_zone, outside_schedule, low_battery, vehicle_on_only, "
                            + "not_available_parked, camera_not_running, off; notArmedReason explains it.",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            JSONObject out = ReadMap.sentryStatus(ReadSources.sentry(), zone());
            return McpToolResult.ok(out).audit("Read Sentry status (" + out.optString("state") + ")");
        }
    }

    // ==================== list_sentry_events ====================

    static final class EventsArgs {
        final Long since;
        final int limit;

        EventsArgs(Long since, int limit) {
            this.since = since;
            this.limit = limit;
        }
    }

    static EventsArgs eventsArgs(JSONObject args, ZoneId zone) throws McpArgs.Invalid {
        Long since = ReadFormat.since(args, zone);
        int limit = McpArgs.intIn(args, "limit", 1, EVENTS_MAX, false, EVENTS_DEFAULT);
        return new EventsArgs(since, limit);
    }

    private static final class SentryEvents extends Tool {
        SentryEvents() {
            super(LIST_SENTRY_EVENTS, "Sentry events",
                    "Recent Sentry events (time, kind, recording id). For alerts, poll every 5–15 minutes "
                            + "with `since` set to the newest event you have seen and notify only on new "
                            + "events — the car cannot push to Muse. Newest first; `since` returns only "
                            + "events after that time; limit 1–20 (default 10); more=true means older "
                            + "matching events were left out. Each event: id (use with get_event_snapshot), "
                            + "time, kind (sentry, or proximity for Proximity Guard), camera, durationSec, "
                            + "hasSnapshot (its detection still is stored; otherwise, while videoAvailable "
                            + "is true, get_event_snapshot cuts a frame from the video, which can take "
                            + "longer), and detected objects when known.",
                    McpSchema.object()
                            .string("since", SINCE_HELP, 40)
                            .integer("limit", "How many events, newest first (default 10).", 1, EVENTS_MAX)
                            .build(),
                    "since", "limit");
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) throws McpArgs.Invalid {
            ZoneId zone = zone();
            EventsArgs a = eventsArgs(args, zone);
            long fromMs = a.since == null ? 0L : ReadFormat.afterSecond(a.since);
            List<JSONObject> rows = ReadSources.eventRows(a.since == null ? null : fromMs,
                    a.limit + 1, true);
            if (rows == null) {
                return unavailable("The car's recordings list isn't available yet (OverDrive is starting "
                        + "or the storage isn't mounted). Try again in a minute.");
            }
            JSONObject out = ReadMap.events(rows, fromMs, a.limit, zone);
            String sinceIso = a.since == null ? null : ReadFormat.iso(a.since, zone);
            String since = sinceIso == null ? "" : " since " + sinceIso;
            return McpToolResult.ok(out).audit("Listed " + out.optInt("count") + " Sentry events" + since);
        }
    }

    // ==================== get_recording_status ====================

    private static final class RecordingStatus extends Tool {
        RecordingStatus() {
            super(GET_RECORDING_STATUS, "Recording status",
                    "Whether dashcam and Sentry recording are on, storage free and total, and the oldest "
                            + "and newest clip.",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            JSONObject out = ReadMap.recording(ReadSources.recording(), zone());
            return McpToolResult.ok(out).audit("Read recording status");
        }
    }

    // ==================== get_automations ====================

    private static final class AutomationsList extends Tool {
        AutomationsList() {
            super(GET_AUTOMATIONS, "Automations",
                    "List the owner's automations and their enabled state. Prefer run_automation by name "
                            + "over raw controls: the owner pre-approved that behaviour when they built it. "
                            + "mode is automatic (runs on its triggers), manual (runs only when asked) or "
                            + "disabled (cannot run); trigger summarises what starts it. run_automation "
                            + "accepts only entries with agentCanRun true: only " + ControlLogic.AGENT_STEPS
                            + " (in ifs and groups too), with no waits or loops and at most 15 s of pauses and "
                            + "500 steps. Any other step (apps, media, volume, screens, lights, doors, windows, "
                            + "unlocking, power, driving settings, variables, shell, web or MQTT) makes it false. "
                            + "A climate step can still start the climate remotely, which switches the car on. "
                            + "The owner's Face ID / fingerprint lock or a service visit (Service Mode) refuses a "
                            + "run, and stops one mid-run; so does an automation or action group the owner starts "
                            + "on the car (Run now, a key, voice).",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            JSONObject out = ReadSources.automations(zone());
            if (out == null) {
                return unavailable("The car's automations aren't available yet. Try again in a minute.");
            }
            return McpToolResult.ok(out).audit("Listed " + out.optInt("count") + " automations");
        }
    }

    // ==================== get_health ====================

    private static final class Health extends Tool {
        Health() {
            super(GET_HEALTH, "Health",
                    "Check the car is reachable and healthy: app version/build, tunnel status, uptime, "
                            + "CPU/memory, storage. Call this first after connecting. A reply without the "
                            + "X-OverDrive: 1 header (for example zrok's HTML 502 page) means the car is "
                            + "offline or asleep: tell the user, don't retry in a loop. Tunnels are listed "
                            + "by kind without addresses.",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            long now = System.currentTimeMillis();
            JSONObject out = ReadMap.health(ReadSources.health(ctx == null ? null : ctx.link, now),
                    ReadSources::stableHost);
            return McpToolResult.ok(out).audit("Read health");
        }
    }

    // ==================== get_notifications ====================

    static final class NotificationArgs {
        final Long since;
        final int limit;
        /** info, warn or critical; null = info (everything). */
        final String minSeverity;

        NotificationArgs(Long since, int limit, String minSeverity) {
            this.since = since;
            this.limit = limit;
            this.minSeverity = minSeverity;
        }
    }

    static NotificationArgs notificationArgs(JSONObject args, ZoneId zone) throws McpArgs.Invalid {
        Long since = ReadFormat.since(args, zone);
        int limit = McpArgs.intIn(args, "limit", 1, NOTIFICATIONS_MAX, false, NOTIFICATIONS_DEFAULT);
        String min = McpArgs.oneOf(args, "min_severity", SEVERITIES, false);
        return new NotificationArgs(since, limit, min);
    }

    private static final class Notifications extends Tool {
        Notifications() {
            super(GET_NOTIFICATIONS, "Notifications",
                    "The car's own alerts (Sentry, charging, doors, login attempts, storage, automations' "
                            + "notices), newest first. Pull, not push: poll every 5–15 minutes with `since` "
                            + "and tell the user only about new ones. `since` returns only newer ones; "
                            + "min_severity info (default, everything), warn or critical; limit 1–50 "
                            + "(default 20); more=true means older matching ones were left out. Links in the "
                            + "text are replaced by [link].",
                    McpSchema.object()
                            .string("since", SINCE_HELP, 40)
                            .integer("limit", "How many notifications, newest first (default 20).", 1,
                                    NOTIFICATIONS_MAX)
                            .enumeration("min_severity", "Lowest severity to include (default info).",
                                    "info", "warn", "critical")
                            .build(),
                    "since", "limit", "min_severity");
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) throws McpArgs.Invalid {
            ZoneId zone = zone();
            NotificationArgs a = notificationArgs(args, zone);
            long fromMs = a.since == null ? 0L : ReadFormat.afterSecond(a.since);
            List<JSONObject> rows = ReadSources.notificationRows(fromMs,
                    ReadMap.severitiesFrom(a.minSeverity), a.limit + 1);
            if (rows == null) {
                return unavailable("The car's notification log isn't available yet (OverDrive is "
                        + "starting). Try again in a minute.");
            }
            JSONObject out = ReadMap.notifications(rows, fromMs, a.minSeverity, a.limit, zone);
            String min = a.minSeverity == null || "info".equals(a.minSeverity) ? "" : " (" + a.minSeverity + "+)";
            return McpToolResult.ok(out).audit("Listed " + out.optInt("count") + " notifications" + min);
        }
    }

    // ==================== list_trips ====================

    static int tripsLimit(JSONObject args) throws McpArgs.Invalid {
        return McpArgs.intIn(args, "limit", 1, TRIPS_MAX, false, TRIPS_DEFAULT);
    }

    private static final class Trips extends Tool {
        Trips() {
            super(LIST_TRIPS, "Trips",
                    "Recent trips: distance, duration, energy, efficiency, and saved-place names when "
                            + "matched. Newest first; limit 1–10 (default 5). Distances in km, energy in "
                            + "kWh, efficiency in kWh/100 km; from/to are saved places within 200 m of the "
                            + "start and end.",
                    McpSchema.object()
                            .integer("limit", "How many trips, newest first (default 5).", 1, TRIPS_MAX)
                            .build(),
                    "limit");
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) throws McpArgs.Invalid {
            int limit = tripsLimit(args);
            List<ReadMap.Trip> trips = ReadSources.trips(limit);
            if (trips == null) {
                return unavailable("The car's trip history isn't available (trip analytics is off, or "
                        + "OverDrive is still starting).");
            }
            JSONObject out = ReadMap.trips(trips, ReadSources.savedPlaces(), zone());
            return McpToolResult.ok(out).audit("Listed " + out.optInt("count") + " trips");
        }
    }

    // ==================== list_saved_places ====================

    private static final class SavedPlaces extends Tool {
        SavedPlaces() {
            super(LIST_SAVED_PLACES, "Saved places",
                    "The owner's saved places by name (Home, Work…), without coordinates. Use a name "
                            + "with set_destination(place).",
                    McpSchema.empty());
        }

        @Override
        McpToolResult run(JSONObject args, McpCallContext ctx) {
            JSONArray places = ReadVehicleMap.placesList(ReadSources.savedPlaces());
            JSONObject out = new JSONObject();
            ReadFormat.put(out, "places", places);
            ReadFormat.put(out, "count", places.length());
            return McpToolResult.ok(out).audit("Listed " + places.length() + " saved places");
        }
    }
}
