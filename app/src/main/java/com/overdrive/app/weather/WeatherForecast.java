package com.overdrive.app.weather;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Locale;

/**
 * One Open-Meteo forecast for a point, as {@link WeatherTemperature} fetches it: the current conditions, the hourly
 * series (two days from local midnight) and two days of highs, lows, sunrise and sunset. Immutable; times are wall
 * clock ms. Unknown values are NaN, {@link #NONE} or 0 (times), never guessed.
 *
 * <p>Parses both of Open-Meteo's time formats (unix seconds, which core asks for, and its local ISO strings), and
 * writes its own compact JSON for the disk cache ({@link #toJson()} / {@link #fromJson}).
 */
public final class WeatherForecast {
    public static final int NONE = Integer.MIN_VALUE;
    public static final long HOUR_MS = 3_600_000L;
    /** Within this of its point, a forecast is the car's (the point is rounded to about 1 km). */
    public static final double SAME_PLACE_KM = 5.0;

    /** The rounded point asked for (2 decimals, about 1 km). */
    public final double lat, lon;
    /** When core fetched it. */
    public final long fetchedAtMs;
    /** The place's UTC offset when fetched, for its local dates. */
    public final int utcOffsetSec;
    /** The place's time zone ("Europe/Lisbon"), or null: its local hours across a clock change. */
    public final String zone;
    private final java.time.ZoneId zoneId;

    // ── current ──────────────────────────────────────────────────────────────────────────────
    public final long currentAtMs;
    public final double tempC, feelsC, precipMm, windKmh, cloudPct, visibilityM, uv;
    /** WMO weather code 0..99, or NONE. */
    public final int code;
    public final int humidityPct;
    /** Degrees the wind blows from, 0..359, or NONE. */
    public final int windDeg;
    /** 1 by day, 0 by night, NONE unknown. */
    public final int isDay;

    // ── hourly: hour starts, oldest first ────────────────────────────────────────────────────
    public final long[] hourAtMs;
    public final float[] hourTempC;
    public final int[] hourCode;
    public final int[] hourPrecipPct;
    public final int[] hourIsDay;

    // ── daily: local midnights, today first ──────────────────────────────────────────────────
    public final long[] dayStartMs;
    public final float[] dayHighC, dayLowC, dayUvMax;
    /** 0 when the sun neither rises nor sets that day (polar night or day: see {@link #hourIsDay}). */
    public final long[] sunriseMs, sunsetMs;
    public final int[] dayCode, dayPrecipPct;

    private WeatherForecast(double lat, double lon, long fetchedAtMs, int utcOffsetSec, String zone, long currentAtMs,
                            double tempC, double feelsC, double precipMm, double windKmh, double cloudPct,
                            double visibilityM, double uv, int code, int humidityPct, int windDeg, int isDay,
                            long[] hourAtMs, float[] hourTempC, int[] hourCode, int[] hourPrecipPct, int[] hourIsDay,
                            long[] dayStartMs, float[] dayHighC, float[] dayLowC, float[] dayUvMax, long[] sunriseMs,
                            long[] sunsetMs, int[] dayCode, int[] dayPrecipPct) {
        this.lat = lat; this.lon = lon; this.fetchedAtMs = fetchedAtMs; this.utcOffsetSec = utcOffsetSec;
        java.time.ZoneId z = null;
        if (zone != null && !zone.isEmpty() && !"GMT".equals(zone)) {
            try {
                z = java.time.ZoneId.of(zone);
            } catch (RuntimeException unknown) {
                z = null;
            }
        }
        this.zone = z != null ? zone : null;
        this.zoneId = z;
        this.currentAtMs = currentAtMs; this.tempC = tempC; this.feelsC = feelsC; this.precipMm = precipMm;
        this.windKmh = windKmh; this.cloudPct = cloudPct; this.visibilityM = visibilityM; this.uv = uv;
        this.code = code; this.humidityPct = humidityPct; this.windDeg = windDeg; this.isDay = isDay;
        this.hourAtMs = hourAtMs; this.hourTempC = hourTempC; this.hourCode = hourCode;
        this.hourPrecipPct = hourPrecipPct; this.hourIsDay = hourIsDay;
        this.dayStartMs = dayStartMs; this.dayHighC = dayHighC; this.dayLowC = dayLowC; this.dayUvMax = dayUvMax;
        this.sunriseMs = sunriseMs; this.sunsetMs = sunsetMs; this.dayCode = dayCode; this.dayPrecipPct = dayPrecipPct;
    }

    /** Whether there is anything to show: a current temperature or an hourly series. */
    public boolean usable() {
        return !Double.isNaN(tempC) || hourAtMs.length > 0;
    }

    // ── reading it at a time ─────────────────────────────────────────────────────────────────

    /** The hourly slot that holds [nowMs], or -1 when the series doesn't reach it. */
    public int hourIndexAt(long nowMs) {
        for (int i = 0; i < hourAtMs.length; i++) {
            if (hourAtMs[i] <= nowMs && nowMs < hourAtMs[i] + HOUR_MS) return i;
        }
        return -1;
    }

    /** The day that holds [nowMs] (its local midnight to the next), or -1. */
    public int dayIndexAt(long nowMs) {
        for (int i = 0; i < dayStartMs.length; i++) {
            long end = i + 1 < dayStartMs.length ? dayStartMs[i + 1] : dayStartMs[i] + 24 * HOUR_MS;
            if (dayStartMs[i] <= nowMs && nowMs < end) return i;
        }
        return -1;
    }

    /** The mean precipitation probability (%) over the [hours] slots from the one holding [nowMs]; -1 for none. */
    public int meanPrecip(long nowMs, int hours) {
        int from = hourIndexAt(nowMs);
        if (from < 0) return -1;
        long sum = 0;
        int n = 0;
        for (int i = from; i < hourAtMs.length && i < from + hours; i++) {
            if (hourPrecipPct[i] == NONE) continue;
            sum += hourPrecipPct[i];
            n++;
        }
        return n == 0 ? -1 : (int) Math.round(sum / (double) n);
    }

    /** The next [hours] slots from the one holding [nowMs] as {local hour, probability %}; empty for none. */
    public int[][] precipSlots(long nowMs, int hours) {
        int from = hourIndexAt(nowMs);
        if (from < 0) return new int[0][];
        int[][] out = new int[Math.min(hours, hourAtMs.length - from)][];
        int n = 0;
        for (int i = from; i < hourAtMs.length && i < from + hours; i++) {
            if (hourPrecipPct[i] == NONE) continue;
            out[n++] = new int[] {localHour(hourAtMs[i]), hourPrecipPct[i]};
        }
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    /** The place's local hour of a wall-clock time: by its time zone when known, else by the offset when fetched. */
    public int localHour(long ms) {
        if (zoneId != null) return java.time.Instant.ofEpochMilli(ms).atZone(zoneId).getHour();
        long s = Math.floorDiv(ms, 1000L) + utcOffsetSec;
        return (int) Math.floorMod(Math.floorDiv(s, 3600L), 24L);
    }

    /** The place's local date of day [i], "YYYY-MM-DD", or "" without one. */
    public String localDate(int i) {
        if (i < 0 || i >= dayStartMs.length) return "";
        // midday of that day, local: clear of any offset rounding
        long s = Math.floorDiv(dayStartMs[i], 1000L) + utcOffsetSec + 12 * 3600;
        return LocalDateTime.ofEpochSecond(s, 0, ZoneOffset.UTC).toLocalDate().toString();
    }

    // ── parsing ──────────────────────────────────────────────────────────────────────────────

    /**
     * The forecast in an Open-Meteo reply for the point ([lat], [lon]) asked at [fetchedAtMs], or null for an error
     * reply or one with nothing usable in it.
     */
    public static WeatherForecast parse(JSONObject root, double lat, double lon, long fetchedAtMs) {
        if (root == null || root.optBoolean("error", false)) return null;
        int offset = root.optInt("utc_offset_seconds", 0);
        if (offset < -16 * 3600 || offset > 16 * 3600) offset = 0;
        String zone = root.optString("timezone", "");
        if (zone.length() > 64) zone = "";
        JSONObject cur = root.optJSONObject("current");
        long currentAt = 0L;
        double temp = Double.NaN, feels = Double.NaN, precip = Double.NaN, wind = Double.NaN, cloud = Double.NaN;
        double vis = Double.NaN, uv = Double.NaN;
        int code = NONE, humidity = NONE, windDeg = NONE, isDay = NONE;
        if (cur != null) {
            currentAt = time(cur.opt("time"), offset, false);
            temp = num(cur, "temperature_2m", -90, 70);
            feels = num(cur, "apparent_temperature", -110, 90);
            precip = num(cur, "precipitation", 0, 500);
            wind = num(cur, "wind_speed_10m", 0, 500);
            cloud = num(cur, "cloud_cover", 0, 100);
            vis = num(cur, "visibility", 0, 1_000_000);
            uv = num(cur, "uv_index", 0, 30);
            code = code(cur.opt("weather_code"));
            humidity = whole(cur.opt("relative_humidity_2m"), 0, 100);
            windDeg = whole(cur.opt("wind_direction_10m"), 0, 360);
            if (windDeg == 360) windDeg = 0;
            isDay = whole(cur.opt("is_day"), 0, 1);
        }
        JSONObject hourly = root.optJSONObject("hourly");
        JSONArray ht = hourly != null ? hourly.optJSONArray("time") : null;
        int hn = ht != null ? Math.min(ht.length(), 24 * 16) : 0;
        long[] hourAt = new long[hn];
        float[] hourTemp = new float[hn];
        int[] hourCode = new int[hn], hourPrecip = new int[hn], hourDay = new int[hn];
        JSONArray hTemp = hourly != null ? hourly.optJSONArray("temperature_2m") : null;
        JSONArray hCode = hourly != null ? hourly.optJSONArray("weather_code") : null;
        JSONArray hPrecip = hourly != null ? hourly.optJSONArray("precipitation_probability") : null;
        JSONArray hDay = hourly != null ? hourly.optJSONArray("is_day") : null;
        int kept = 0;
        for (int i = 0; i < hn; i++) {
            long at = time(ht.opt(i), offset, false);
            if (at <= 0L) continue;
            hourAt[kept] = at;
            hourTemp[kept] = (float) num(hTemp, i, -90, 70);
            hourCode[kept] = code(opt(hCode, i));
            hourPrecip[kept] = whole(opt(hPrecip, i), 0, 100);
            hourDay[kept] = whole(opt(hDay, i), 0, 1);
            kept++;
        }
        if (kept < hn) {
            hourAt = Arrays.copyOf(hourAt, kept); hourTemp = Arrays.copyOf(hourTemp, kept);
            hourCode = Arrays.copyOf(hourCode, kept); hourPrecip = Arrays.copyOf(hourPrecip, kept);
            hourDay = Arrays.copyOf(hourDay, kept);
        }
        JSONObject daily = root.optJSONObject("daily");
        JSONArray dt = daily != null ? daily.optJSONArray("time") : null;
        int dn = dt != null ? Math.min(dt.length(), 16) : 0;
        long[] dayStart = new long[dn], rise = new long[dn], set = new long[dn];
        float[] high = new float[dn], low = new float[dn], uvMax = new float[dn];
        int[] dayCode = new int[dn], dayPrecip = new int[dn];
        JSONArray dHigh = daily != null ? daily.optJSONArray("temperature_2m_max") : null;
        JSONArray dLow = daily != null ? daily.optJSONArray("temperature_2m_min") : null;
        JSONArray dUv = daily != null ? daily.optJSONArray("uv_index_max") : null;
        JSONArray dCode = daily != null ? daily.optJSONArray("weather_code") : null;
        JSONArray dPrecip = daily != null ? daily.optJSONArray("precipitation_probability_max") : null;
        JSONArray dRise = daily != null ? daily.optJSONArray("sunrise") : null;
        JSONArray dSet = daily != null ? daily.optJSONArray("sunset") : null;
        int dk = 0;
        for (int i = 0; i < dn; i++) {
            long at = time(dt.opt(i), offset, true);
            if (at <= 0L) continue;
            dayStart[dk] = at;
            high[dk] = (float) num(dHigh, i, -90, 70);
            low[dk] = (float) num(dLow, i, -90, 70);
            uvMax[dk] = (float) num(dUv, i, 0, 30);
            dayCode[dk] = code(opt(dCode, i));
            dayPrecip[dk] = whole(opt(dPrecip, i), 0, 100);
            long r = time(opt(dRise, i), offset, false);
            long s = time(opt(dSet, i), offset, false);
            // polar night and day: Open-Meteo gives the same instant for both (the day's start)
            if (r > 0L && s > r) { rise[dk] = r; set[dk] = s; }
            dk++;
        }
        if (dk < dn) {
            dayStart = Arrays.copyOf(dayStart, dk); rise = Arrays.copyOf(rise, dk); set = Arrays.copyOf(set, dk);
            high = Arrays.copyOf(high, dk); low = Arrays.copyOf(low, dk); uvMax = Arrays.copyOf(uvMax, dk);
            dayCode = Arrays.copyOf(dayCode, dk); dayPrecip = Arrays.copyOf(dayPrecip, dk);
        }
        WeatherForecast f = new WeatherForecast(lat, lon, fetchedAtMs, offset, zone, currentAt, temp, feels, precip, wind,
                cloud, vis, uv, code, humidity, windDeg, isDay, hourAt, hourTemp, hourCode, hourPrecip, hourDay,
                dayStart, high, low, uvMax, rise, set, dayCode, dayPrecip);
        return f.usable() ? f : null;
    }

    /** Unix seconds, or a local ISO date-time ("2026-12-06T14:00") or date ([date]) at [offset], as wall ms; 0 for none. */
    static long time(Object o, int offset, boolean date) {
        if (o instanceof Number) {
            long s = ((Number) o).longValue();
            return s > 0L ? s * 1000L : 0L;
        }
        if (!(o instanceof String)) return 0L;
        String s = ((String) o).trim();
        try {
            if (date || s.length() == 10) {
                return LocalDate.parse(s).atStartOfDay().toEpochSecond(ZoneOffset.ofTotalSeconds(offset)) * 1000L;
            }
            return LocalDateTime.parse(s).toEpochSecond(ZoneOffset.ofTotalSeconds(offset)) * 1000L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static Object opt(JSONArray a, int i) {
        return a == null || i >= a.length() ? null : a.opt(i);
    }

    private static double num(JSONObject o, String key, double min, double max) {
        return range(o.opt(key), min, max);
    }

    private static double num(JSONArray a, int i, double min, double max) {
        return range(opt(a, i), min, max);
    }

    private static double range(Object o, double min, double max) {
        if (!(o instanceof Number)) return Double.NaN;
        double v = ((Number) o).doubleValue();
        return Double.isNaN(v) || v < min || v > max ? Double.NaN : v;
    }

    private static int whole(Object o, int min, int max) {
        double v = range(o, min, max);
        return Double.isNaN(v) ? NONE : (int) Math.round(v);
    }

    private static int code(Object o) {
        return whole(o, 0, 99);
    }

    // ── the disk cache ───────────────────────────────────────────────────────────────────────

    /** This forecast in core's own compact JSON (the disk cache, never sent anywhere). */
    public JSONObject toJson() throws org.json.JSONException {
        JSONObject o = new JSONObject();
        o.put("lat", lat).put("lon", lon).put("at", fetchedAtMs).put("off", utcOffsetSec).put("cur", currentAtMs);
        if (zone != null) o.put("tz", zone);
        put(o, "t", tempC); put(o, "f", feelsC); put(o, "p", precipMm); put(o, "w", windKmh); put(o, "c", cloudPct);
        put(o, "v", visibilityM); put(o, "uv", uv);
        o.put("code", code).put("hum", humidityPct).put("wd", windDeg).put("day", isDay);
        o.put("hAt", longs(hourAtMs)).put("hT", floats(hourTempC)).put("hC", ints(hourCode))
                .put("hP", ints(hourPrecipPct)).put("hD", ints(hourIsDay));
        o.put("dAt", longs(dayStartMs)).put("dH", floats(dayHighC)).put("dL", floats(dayLowC))
                .put("dU", floats(dayUvMax)).put("dR", longs(sunriseMs)).put("dS", longs(sunsetMs))
                .put("dC", ints(dayCode)).put("dP", ints(dayPrecipPct));
        return o;
    }

    /** A forecast {@link #toJson()} wrote, or null when it doesn't read. */
    public static WeatherForecast fromJson(JSONObject o) {
        if (o == null) return null;
        try {
            long[] hAt = longs(o.getJSONArray("hAt"));
            long[] dAt = longs(o.getJSONArray("dAt"));
            int hn = hAt.length, dn = dAt.length;
            WeatherForecast f = new WeatherForecast(o.getDouble("lat"), o.getDouble("lon"), o.getLong("at"),
                    o.optInt("off", 0), o.optString("tz", null), o.optLong("cur", 0L), get(o, "t"), get(o, "f"),
                    get(o, "p"), get(o, "w"),
                    get(o, "c"), get(o, "v"), get(o, "uv"), o.optInt("code", NONE), o.optInt("hum", NONE),
                    o.optInt("wd", NONE), o.optInt("day", NONE),
                    hAt, floats(o.getJSONArray("hT"), hn), ints(o.getJSONArray("hC"), hn),
                    ints(o.getJSONArray("hP"), hn), ints(o.getJSONArray("hD"), hn),
                    dAt, floats(o.getJSONArray("dH"), dn), floats(o.getJSONArray("dL"), dn),
                    floats(o.getJSONArray("dU"), dn), longs(o.getJSONArray("dR"), dn), longs(o.getJSONArray("dS"), dn),
                    ints(o.getJSONArray("dC"), dn), ints(o.getJSONArray("dP"), dn));
            return f.usable() && f.fetchedAtMs > 0L ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void put(JSONObject o, String k, double v) throws org.json.JSONException {
        if (!Double.isNaN(v)) o.put(k, v);
    }

    private static double get(JSONObject o, String k) {
        return o.has(k) ? o.optDouble(k, Double.NaN) : Double.NaN;
    }

    private static JSONArray longs(long[] v) {
        JSONArray a = new JSONArray();
        for (long x : v) a.put(x);
        return a;
    }

    private static JSONArray ints(int[] v) {
        JSONArray a = new JSONArray();
        for (int x : v) a.put(x);
        return a;
    }

    private static JSONArray floats(float[] v) throws org.json.JSONException {
        JSONArray a = new JSONArray();
        // NaN is not JSON: null stands for it
        for (float x : v) a.put(Float.isNaN(x) ? JSONObject.NULL : (Object) (double) x);
        return a;
    }

    private static long[] longs(JSONArray a) {
        return longs(a, a.length());
    }

    private static long[] longs(JSONArray a, int n) {
        long[] v = new long[n];
        for (int i = 0; i < n; i++) v[i] = a.optLong(i, 0L);
        return v;
    }

    private static int[] ints(JSONArray a, int n) {
        int[] v = new int[n];
        for (int i = 0; i < n; i++) v[i] = a.optInt(i, NONE);
        return v;
    }

    private static float[] floats(JSONArray a, int n) {
        float[] v = new float[n];
        for (int i = 0; i < n; i++) v[i] = a.isNull(i) ? Float.NaN : (float) a.optDouble(i, Double.NaN);
        return v;
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "WeatherForecast{%.2f,%.2f at=%d t=%.1f code=%d hours=%d days=%d}",
                lat, lon, fetchedAtMs, tempC, code, hourAtMs.length, dayStartMs.length);
    }
}
