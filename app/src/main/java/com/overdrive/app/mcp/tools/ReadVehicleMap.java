package com.overdrive.app.mcp.tools;

import com.overdrive.app.byd.BydVehicleData;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure mapping for get_vehicle_status, get_location and the saved places. The input is the Home
 * Assistant telemetry snapshot ({@code MqttConnectionManager}): keys and units as
 * {@code TelemetryFieldCatalog} documents them (km, °C, kPa, V, µg/m³; vd_timestamp in seconds).
 * A value the car didn't report is left out, never sent as 0/false.
 */
final class ReadVehicleMap {

    /** Saved places count as "here" within this distance. */
    static final double NEAR_PLACE_M = 200.0;
    /** GPS speed and heading are shown only from a fix this fresh. */
    static final long LIVE_SPEED_MAX_AGE_MS = 5_000L;
    /** GPS course exists only while moving (m/s); a missing bearing also reads 0. */
    static final double MOVING_MPS = 1.0;

    private static final String[] GEARS = {"P", "R", "N", "D", "M", "S"};
    private static final String[] WINDOW_KEYS = {
            "frontLeftPercent", "frontRightPercent", "rearLeftPercent", "rearRightPercent"};
    private static final String[] DOOR_KEYS = {
            "frontLeft", "frontRight", "rearLeft", "rearRight", "bonnet", "boot", "fuelDoor"};
    private static final String[] TYRE_KEYS = {"frontLeft", "frontRight", "rearLeft", "rearRight"};
    private static final String[] TYRE_SUFFIX = {"fl", "fr", "rl", "rr"};

    private ReadVehicleMap() {}

    // ==================== vehicle status ====================

    /**
     * The status object, or null when the snapshot holds no vehicle reading at all.
     *
     * @param doors [lf, rf, lr, rr, hood, trunk, fuelCap] (1 open, 0 closed, -1 unknown), or null
     * @param lockUnconfirmed the lock rail read "unlocked" once after "locked"; {@code locked}
     *                        still shows the old state until a second read, so it is withheld
     */
    static JSONObject status(JSONObject t, int[] doors, boolean lockUnconfirmed, long nowMs,
                             ZoneId zone) {
        if (t == null) return null;
        double vdSec = ReadFormat.num(t, "vd_timestamp");
        boolean vehicle = vdSec > 0;
        double soc = ReadFormat.numIn(t, "soc", 0, 100);
        if (!vehicle && Double.isNaN(soc)) return null;

        JSONObject out = new JSONObject();
        if (vehicle) {
            long vdMs = (long) (vdSec * 1000.0);
            ReadFormat.put(out, "observedAt", ReadFormat.iso(vdMs, zone));
            // An age across the moment the clock was set would be years, not seconds.
            if ((vdMs >= ReadFormat.CLOCK_FLOOR_MS) == (nowMs >= ReadFormat.CLOCK_FLOOR_MS)) {
                ReadFormat.put(out, "dataAgeSec", ReadFormat.ageSec(vdMs, nowMs));
            }
        }

        JSONObject battery = new JSONObject();
        ReadFormat.putNum(battery, "percent", soc);
        ReadFormat.putNum(battery, "rangeKm", ReadFormat.numIn(t, "ev_range_km", 0, 1500));
        ReadFormat.putNum(battery, "tempC", ReadFormat.numIn(t, "batt_temp", -40, 80));
        ReadFormat.putNum(battery, "healthPercent",
                round1(ReadFormat.numIn(t, "soh", 1, 110)));
        ReadFormat.putNum(battery, "remainingKwh",
                round1(ReadFormat.numIn(t, "capacity", 0.1, 250)));
        ReadFormat.putObj(out, "battery", battery);

        // A tank level is the PHEV signal: BEVs never report one (a BEV's fuel range reads 0).
        double fuelPct = ReadFormat.numIn(t, "fuel_pct", 0, 100);
        if (!Double.isNaN(fuelPct)) {
            JSONObject fuel = new JSONObject();
            ReadFormat.putNum(fuel, "percent", fuelPct);
            ReadFormat.putNum(fuel, "rangeKm", ReadFormat.numIn(t, "fuel_range_km", 0, 3000));
            ReadFormat.putObj(out, "fuel", fuel);
        }

        if (vehicle) ReadFormat.putObj(out, "charging", charging(t));

        JSONObject climate = new JSONObject();
        double cabin = ReadFormat.numIn(t, "cabin_temp", -40, 85);
        if (Double.isNaN(cabin)) cabin = ReadFormat.numIn(t, "inside_temp", -40, 85);
        ReadFormat.putNum(climate, "cabinTempC", round1(cabin));
        ReadFormat.putNum(climate, "outsideTempC", round1(ReadFormat.numIn(t, "ext_temp", -60, 70)));
        // A stale climate reading on a car that is off reads "off" in the car's own UI too.
        Integer power = ReadFormat.intIn(t, "power_level", 0, 3);
        if (power != null && power >= 2) {
            Integer ac = ReadFormat.intIn(t, "ac_on", 0, 1);
            if (ac != null) ReadFormat.put(climate, "acOn", ac == 1);
            ReadFormat.put(climate, "setpointC", ReadFormat.intIn(t, "climate_setpoint", 15, 33));
        }
        ReadFormat.putObj(out, "climate", climate);

        Integer locked = ReadFormat.intIn(t, "locked", 0, 1);
        if (locked != null && !(lockUnconfirmed && locked == 1)) {
            ReadFormat.put(out, "locked", locked == 1);
        } else if (lockUnconfirmed) {
            ReadFormat.put(out, "lockUnconfirmed", true);
        }

        ReadFormat.putObj(out, "doors", doors(doors, ReadFormat.intIn(t, "door_open", 0, 1)));
        windows(t, out);
        ReadFormat.putObj(out, "tyres", tyres(t));

        if (vehicle) {
            ReadFormat.putNum(out, "speedKmh", round1(ReadFormat.numIn(t, "speed", 0, 300)));
            String gear = gear(t.opt("gear"));
            if (gear != null) ReadFormat.put(out, "gear", gear);
            Integer parked = ReadFormat.intIn(t, "is_parked", 0, 1);
            if (parked != null) ReadFormat.put(out, "parked", parked == 1);
        }
        if (power != null) ReadFormat.put(out, "powerState", powerState(power));
        ReadFormat.putNum(out, "battery12vVolts", round1(ReadFormat.numIn(t, "volt_12v", 6, 18)));
        ReadFormat.putNum(out, "odometerKm", round1(ReadFormat.numIn(t, "odometer", 0.1, 3_000_000)));

        JSONObject pm = new JSONObject();
        ReadFormat.put(pm, "insideUgM3", ReadFormat.intIn(t, "pm25_inside", 0, BydVehicleData.PM25_MAX));
        ReadFormat.put(pm, "outsideUgM3", ReadFormat.intIn(t, "pm25_outside", 0, BydVehicleData.PM25_MAX));
        ReadFormat.putObj(out, "pm25", pm);
        return out;
    }

    /**
     * Charging block. {@code is_charging} is the resolved verdict (a CV taper counts); the gun
     * state says plugged or not (1 unplugged, 2 AC, 3 DC, 4 AC/DC, 5 supplying power / V2L).
     */
    static JSONObject charging(JSONObject t) {
        JSONObject c = new JSONObject();
        Integer flag = ReadFormat.intIn(t, "is_charging", 0, 1);
        Integer gun = ReadFormat.intIn(t, "charging_gun", 0, 9);
        Integer v2l = ReadFormat.intIn(t, "charging_v2l", 0, 1);
        boolean supplying = (gun != null && gun == 5) || (v2l != null && v2l == 1);
        boolean charging = flag != null && flag == 1 && !supplying;

        String state = null;
        if (supplying) state = "supplying_power";
        else if (charging) state = "charging";
        else if (gun != null && gun >= 2 && gun <= 4) state = "plugged_in";
        else if (gun != null && gun == 1) state = "unplugged";
        else if (flag != null) state = "not_charging";
        if (state == null) return c;
        ReadFormat.put(c, "state", state);
        ReadFormat.put(c, "charging", charging);
        if (gun != null && gun >= 1 && gun <= 5) ReadFormat.put(c, "pluggedIn", gun >= 2);

        if (charging) {
            Integer dc = ReadFormat.intIn(t, "is_dcfc", 0, 1);
            if (dc != null) ReadFormat.put(c, "type", dc == 1 ? "dc" : "ac");
            double kw = ReadFormat.numIn(t, "charge_power", 0.1, 500);
            ReadFormat.putNum(c, "powerKw", round1(kw));
            Integer h = ReadFormat.intIn(t, "charging_eta_hours", 0, 254);
            Integer m = ReadFormat.intIn(t, "charging_eta_minutes", 0, 59);
            if (h != null || m != null) {
                ReadFormat.put(c, "etaMin", (h != null ? h * 60 : 0) + (m != null ? m : 0));
            }
        }
        // Only a charge limit the car read back after a verified write path.
        Integer capOn = ReadFormat.intIn(t, "charge_cap_enabled", 0, 1);
        Integer cap = ReadFormat.intIn(t, "charge_cap_percent", 50, 100);
        if (capOn != null && cap != null) {
            ReadFormat.put(c, "limitEnabled", capOn == 1);
            if (capOn == 1) ReadFormat.put(c, "limitPercent", cap);
        }
        return c;
    }

    /** Per-door open/closed, plus anyOpen; unknown doors are left out. */
    static JSONObject doors(int[] states, Integer doorOpenFlag) {
        JSONObject d = new JSONObject();
        if (states != null) {
            for (int i = 0; i < DOOR_KEYS.length && i < states.length; i++) {
                if (states[i] == 1) ReadFormat.put(d, DOOR_KEYS[i], "open");
                else if (states[i] == 0) ReadFormat.put(d, DOOR_KEYS[i], "closed");
            }
        }
        Boolean any = anyDoorOpen(states);
        if (any == null && doorOpenFlag != null) any = doorOpenFlag == 1;
        if (any != null) ReadFormat.put(d, "anyOpen", any);
        return d;
    }

    /**
     * Same rule as the Home Assistant "Doors" sensor: true once a door, the bonnet or the boot
     * reads open; false once all four doors read closed and nothing reads open; else unknown.
     */
    static Boolean anyDoorOpen(int[] s) {
        if (s == null || s.length < 6) return null;
        for (int i = 0; i < 6; i++) {
            if (s[i] == 1) return Boolean.TRUE;
        }
        for (int i = 0; i < 4; i++) {
            if (s[i] != 0) return null;
        }
        return Boolean.FALSE;
    }

    /** window_open = [lf, rf, lr, rr, sunroof, sunshade] in % open. */
    private static void windows(JSONObject t, JSONObject out) {
        JSONArray w = t.optJSONArray("window_open");
        JSONObject win = new JSONObject();
        boolean anyOpen = false;
        boolean allSides = w != null && w.length() >= 4;
        for (int i = 0; i < WINDOW_KEYS.length; i++) {
            Integer p = ReadFormat.slot(w, i, 0, 100);
            if (p == null) {
                allSides = false;
                continue;
            }
            ReadFormat.put(win, WINDOW_KEYS[i], p);
            if (p > 0) anyOpen = true;
        }
        if (anyOpen) ReadFormat.put(win, "anyOpen", true);
        else if (allSides) ReadFormat.put(win, "anyOpen", false);
        ReadFormat.putObj(out, "windows", win);

        Integer roof = ReadFormat.slot(w, 4, 0, 100);
        if (roof == null) roof = ReadFormat.intIn(t, "sunroof_pos", 0, 100);
        Integer shade = ReadFormat.slot(w, 5, 0, 100);
        if (shade == null) shade = ReadFormat.intIn(t, "sunshade_pct", 0, 100);
        if (roof != null) ReadFormat.put(out, "sunroofOpenPercent", roof);
        if (shade != null) ReadFormat.put(out, "sunshadeOpenPercent", shade);
    }

    /** Pressures in kPa, temperatures in °C, a reported leak as slow/fast. */
    private static JSONObject tyres(JSONObject t) {
        JSONObject all = new JSONObject();
        for (int i = 0; i < TYRE_KEYS.length; i++) {
            JSONObject one = new JSONObject();
            ReadFormat.put(one, "pressureKpa", ReadFormat.intIn(t, "tyre_p_" + TYRE_SUFFIX[i], 1, 600));
            ReadFormat.put(one, "tempC", ReadFormat.intIn(t, "tyre_t_" + TYRE_SUFFIX[i], -40, 120));
            Integer leak = ReadFormat.intIn(t, "tyre_leak_" + TYRE_SUFFIX[i], 0, 2);
            if (leak != null && leak > 0) ReadFormat.put(one, "leak", leak == 1 ? "slow" : "fast");
            ReadFormat.putObj(all, TYRE_KEYS[i], one);
        }
        return all;
    }

    static String gear(Object v) {
        if (!(v instanceof String)) return null;
        for (String g : GEARS) {
            if (g.equals(v)) return g;
        }
        return null;
    }

    static String powerState(int level) {
        switch (level) {
            case 0: return "off";
            case 1: return "accessory";
            case 2: return "on";
            default: return "ready";
        }
    }

    private static double round1(double d) {
        return Double.isNaN(d) ? d : ReadFormat.round1(d);
    }

    // ==================== location ====================

    /** A GPS fix as the daemon holds it. */
    static final class Fix {
        double lat = Double.NaN;
        double lon = Double.NaN;
        /** m/s */
        double speedMps = Double.NaN;
        double headingDeg = Double.NaN;
        double accuracyM = Double.NaN;
        /** The fix's own wall-clock time, 0 when unreported. */
        long fixTimeUtcMs;
        /** When the position was last received; for a fix restored from the cache, when it was saved. */
        long lastUpdateMs;
        /** Monotonic fix age, -1 when unknown (e.g. restored from the cache after a restart). */
        long fixAgeMs = -1L;
        boolean fromCache;
    }

    /** One saved place; coordinates never leave the car. */
    static final class Place {
        final String name;
        final String kind;
        final double lat;
        final double lon;

        Place(String name, String kind, double lat, double lon) {
            this.name = name;
            this.kind = kind;
            this.lat = lat;
            this.lon = lon;
        }
    }

    /**
     * The location object, or null without a usable fix.
     *
     * @param parkedSinceMs start of the current park (0 when unknown)
     * @param carOn the car's power state when known
     * @param area a cached locality label ("Indiranagar, Bengaluru, India"), or null
     */
    static JSONObject location(Fix f, long nowMs, ZoneId zone, List<Place> places,
                               long parkedSinceMs, Boolean carOn, String area) {
        if (f == null || !ReadFormat.validCoordinates(f.lat, f.lon)) return null;
        JSONObject out = new JSONObject();
        ReadFormat.putNum(out, "lat", ReadFormat.round6(f.lat));
        ReadFormat.putNum(out, "lon", ReadFormat.round6(f.lon));
        if (f.accuracyM > 0 && f.accuracyM < 10_000) {
            ReadFormat.putNum(out, "accuracyM", Math.round(f.accuracyM));
        }
        // Course and speed describe motion now: only from a fix this fresh. Heading is the course
        // over ground, so only while moving; 0 is north and kept.
        boolean fresh = f.fixAgeMs >= 0 && f.fixAgeMs <= LIVE_SPEED_MAX_AGE_MS;
        if (fresh && f.speedMps >= MOVING_MPS && f.headingDeg >= 0 && f.headingDeg <= 360) {
            ReadFormat.putNum(out, "headingDeg", Math.round(f.headingDeg) % 360);
        }
        if (fresh && f.speedMps >= 0 && f.speedMps < 100) {
            ReadFormat.putNum(out, "speedKmh", ReadFormat.round1(f.speedMps * 3.6));
        }
        // The fix's own time, else now minus its monotonic age, else (a fix restored after a
        // restart, whose fix time the cache doesn't keep) when the position was last saved.
        long fixAt = f.fixTimeUtcMs > 0 ? f.fixTimeUtcMs
                : f.fixAgeMs >= 0 ? nowMs - f.fixAgeMs
                : f.fromCache && f.lastUpdateMs > 0 ? f.lastUpdateMs : 0L;
        boolean fixAtTrusted = fixAt >= ReadFormat.CLOCK_FLOOR_MS && fixAt <= nowMs + 60_000L;
        if (fixAtTrusted) ReadFormat.put(out, "fixTime", ReadFormat.iso(fixAt, zone));
        if (f.fixAgeMs >= 0) {
            ReadFormat.put(out, "ageSec", f.fixAgeMs / 1000L);
        } else if (fixAtTrusted) {
            ReadFormat.put(out, "ageSec", ReadFormat.ageSec(fixAt, nowMs));
        }
        if (f.fromCache) ReadFormat.put(out, "fromCache", true);
        if (carOn != null) ReadFormat.put(out, "carOn", carOn);
        if (parkedSinceMs >= ReadFormat.CLOCK_FLOOR_MS && parkedSinceMs <= nowMs
                && !Boolean.TRUE.equals(carOn)) {
            ReadFormat.put(out, "parkedSince", ReadFormat.iso(parkedSinceMs, zone));
        }
        Nearest near = nearest(places, f.lat, f.lon, NEAR_PLACE_M);
        if (near != null) {
            JSONObject p = new JSONObject();
            ReadFormat.put(p, "name", near.place.name);
            ReadFormat.putNum(p, "distanceM", Math.round(near.distanceM));
            ReadFormat.put(out, "nearestSavedPlace", p);
        }
        String a = ReadFormat.text(area, 80);
        if (a != null) ReadFormat.put(out, "area", a);
        return out;
    }

    static final class Nearest {
        final Place place;
        final double distanceM;

        Nearest(Place place, double distanceM) {
            this.place = place;
            this.distanceM = distanceM;
        }
    }

    /** The closest place within {@code maxM}, else null. */
    static Nearest nearest(List<Place> places, double lat, double lon, double maxM) {
        if (places == null || !ReadFormat.validCoordinates(lat, lon)) return null;
        Nearest best = null;
        for (Place p : places) {
            if (p == null || !ReadFormat.validCoordinates(p.lat, p.lon)) continue;
            double d = ReadFormat.distanceM(lat, lon, p.lat, p.lon);
            if (d <= maxM && (best == null || d < best.distanceM)) best = new Nearest(p, d);
        }
        return best;
    }

    /** The name of the saved place within {@link #NEAR_PLACE_M}, else null. */
    static String placeNameNear(List<Place> places, double lat, double lon) {
        Nearest n = nearest(places, lat, lon, NEAR_PLACE_M);
        return n == null ? null : n.place.name;
    }

    // ==================== saved places ====================

    /** "home" / "work" by name, else "place". */
    static String kindOf(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (n.equals("home")) return "home";
        if (n.equals("work") || n.equals("office")) return "work";
        return "place";
    }

    /** A saved place's name in the form set_destination(place) matches ({@link ReadFormat#placeName}). */
    static String placeName(String raw) {
        return ReadFormat.placeName(raw);
    }

    /** [{name, kind}] in the car's order, one entry per name (case-insensitive). No coordinates. */
    static JSONArray placesList(List<Place> places) {
        Map<String, Place> byName = new LinkedHashMap<>();
        if (places != null) {
            for (Place p : places) {
                if (p == null || p.name == null) continue;
                String key = p.name.toLowerCase(Locale.ROOT);
                if (!byName.containsKey(key)) byName.put(key, p);
            }
        }
        JSONArray out = new JSONArray();
        for (Place p : byName.values()) {
            JSONObject o = new JSONObject();
            ReadFormat.put(o, "name", p.name);
            ReadFormat.put(o, "kind", p.kind);
            out.put(o);
        }
        return out;
    }

    /** Saved places from (name, lat, lon) rows; unnamed rows are dropped. */
    static List<Place> places(List<String> names, List<double[]> coords) {
        List<Place> out = new ArrayList<>();
        for (int i = 0; i < names.size() && i < coords.size(); i++) {
            String name = placeName(names.get(i));
            double[] c = coords.get(i);
            if (name == null || c == null || c.length < 2) continue;
            out.add(new Place(name, kindOf(name), c[0], c[1]));
        }
        return out;
    }
}
