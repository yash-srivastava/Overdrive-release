package com.overdrive.app.weather;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.mqtt.ProxyHelper;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Core's weather from Open-Meteo, keyed on the car's GPS: ONE forecast cache and ONE network path for every caller
 * (the automation temperature fallback and rain trigger, ABRP {@code ext_temp}, Trip Briefing, Custom Layouts'
 * environment, the assistant and the home's weather card), not a copy per caller.
 *
 * <p>One request ({@link WeatherForecast}) serves them all: the current conditions, the hourly series of two days
 * and today's and tomorrow's highs, lows, sunrise and sunset. Each caller says how fresh it needs it:
 * <ul>
 *   <li>{@link #getCached()} and the other getters return what is cached at once, never touching the network.</li>
 *   <li>{@link #refreshAsync(double, double)} (automations, Custom Layouts) kicks a background fetch once the cache
 *       is 10 min old. Cheap to call every poll.</li>
 *   <li>{@link #fetchNow(double, double)} (ABRP, Trip Briefing) does the same on the caller's thread, bounded.</li>
 *   <li>{@link #refreshForWidget(double, double, boolean)} (the weather card, only while the launcher shows it) every
 *       20 min, or once the car moved 5 km, with the air quality hourly while the card shows that too; a head unit
 *       that is idle or parked overnight with the card out of sight asks nothing for it.</li>
 * </ul>
 *
 * <p>Privacy: only the point rounded to two decimals (about 1 km) is sent, with a generic user agent and no
 * identifier. Offline: failures back off (2 min doubling to 20 min) and the cache, kept on disk across restarts,
 * rides out the gap. On ACC-off the head-unit data interface briefly drops ~17 s after park but self-recovers ~3 min
 * later while still parked, so a failed fetch is simply retried later.
 */
public final class WeatherTemperature {
    private static final DaemonLogger logger = DaemonLogger.getInstance("WeatherTemperature");

    // Reuse OkHttp's dispatcher and connection pool across every weather request. Constructing a fresh client for
    // every refresh defeats keep-alive reuse and creates separate dispatcher pools.
    private static final OkHttpClient WEATHER_CLIENT = new OkHttpClient.Builder()
            .proxySelector(ProxyHelper.chainProxySelector())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build();
    // fetchNow is used by the telemetry/ABRP path and intentionally retains
    // its tighter three-second network budget while sharing the base pool.
    private static final OkHttpClient WEATHER_FAST_CLIENT = WEATHER_CLIENT.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build();

    private static final String USER_AGENT = "OverDrive/1.0";
    private static final String FORECAST_URL = "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
            + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,precipitation,weather_code,"
            + "cloud_cover,visibility,wind_speed_10m,wind_direction_10m,uv_index"
            + "&hourly=temperature_2m,weather_code,precipitation_probability,is_day"
            + "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max,"
            + "precipitation_probability_max"
            + "&timezone=auto&forecast_days=2&timeformat=unixtime";
    private static final String AIR_URL = "https://air-quality-api.open-meteo.com/v1/air-quality"
            + "?latitude=%.2f&longitude=%.2f&current=pm2_5,us_aqi,european_aqi&timeformat=unixtime";
    /** Replies are a few KB; anything far larger is not Open-Meteo's. */
    private static final long MAX_BODY = 256 * 1024;
    private static final String CACHE_FILE = "weather_cache.json";

    /** The temperature, rain and conditions getters give nothing past this age (an automation must not act on it). */
    private static final long STALE_MS = 60 * 60 * 1000; // 1 h
    /** The "rain likely" trigger's window: the mean over this many hours. */
    private static final int PRECIP_HOURS = 6;

    // ── the one cache ────────────────────────────────────────────────────────────────────────
    private static volatile WeatherForecast forecast;
    private static volatile Conditions conditions;
    private static volatile WeatherAir air;
    private static volatile boolean diskLoaded;
    private static final Object DISK_LOCK = new Object();

    // ── fetching: one at a time ──────────────────────────────────────────────────────────────
    private static final ReentrantLock FETCH_LOCK = new ReentrantLock();
    private static final AtomicBoolean fetchInFlight = new AtomicBoolean(false);
    private static volatile int failures;
    private static volatile long lastFailureAtMs;
    private static volatile int airFailures;
    private static volatile long airLastFailureAtMs;

    /** {@link #widgetStatus}: a forecast to show. */
    public static final int STATUS_READY = 1;
    /** No location yet, and nothing cached. */
    public static final int STATUS_NO_LOCATION = 2;
    /** The first fetch is on its way. */
    public static final int STATUS_LOADING = 3;
    /** Fetches fail (offline) and nothing is cached. */
    public static final int STATUS_UNAVAILABLE = 4;

    /** WMO weather code, cloud cover 0..1, visibility in metres and wind in km/h; NaN where Open-Meteo omits one. */
    public static final class Conditions {
        public final int code;
        public final double cloud;
        public final double visibilityM;
        public final double windKmh;
        public final long fetchedAtMs;

        Conditions(int code, double cloud, double visibilityM, double windKmh, long fetchedAtMs) {
            this.code = code;
            this.cloud = cloud;
            this.visibilityM = visibilityM;
            this.windKmh = windKmh;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    private WeatherTemperature() {}

    // ── getters: never block on the network ──────────────────────────────────────────────────

    /** The cached forecast, whatever its age; the disk cache is read once, on the first ask. */
    private static WeatherForecast current() {
        WeatherForecast f = forecast;
        if (f == null && !diskLoaded) {
            loadDisk();
            f = forecast;
        }
        return f;
    }

    /** The cached forecast for the weather card, or null when there is none or it is over a day old. */
    public static WeatherForecast getCachedForecast() {
        WeatherForecast f = current();
        if (f == null) return null;
        long age = System.currentTimeMillis() - f.fetchedAtMs;
        return age > WeatherRefreshPolicy.SHOW_MAX_AGE_MS ? null : f;
    }

    /** The cached air quality, or null when there is none or it is over three hours old. */
    public static WeatherAir getCachedAir() {
        current();
        WeatherAir a = air;
        if (a == null) return null;
        long age = System.currentTimeMillis() - a.fetchedAtMs;
        return age < 0L || age > WeatherRefreshPolicy.AIR_SHOW_MAX_AGE_MS ? null : a;
    }

    /** The cache within the getters' hour, or null. */
    private static WeatherForecast fresh() {
        WeatherForecast f = current();
        if (f == null) return null;
        long age = System.currentTimeMillis() - f.fetchedAtMs;
        return age < 0L || age > STALE_MS ? null : f;
    }

    /** The last fetched current conditions, or null if none yet or older than an hour. Never blocks. */
    public static Conditions getCachedConditions() {
        Conditions c = conditions;
        if (c == null) {
            current();
            c = conditions;
        }
        if (c == null || System.currentTimeMillis() - c.fetchedAtMs > STALE_MS) return null;
        return c;
    }

    /**
     * Mean precipitation probability (%) over roughly the next {@value #PRECIP_HOURS} hours, or -1 if none fetched
     * yet / the cache is stale. Never blocks. Pair with {@link #refreshAsync} on the poll thread the same way as
     * {@link #getCached()}.
     */
    public static int getCachedPrecipProbability() {
        WeatherForecast f = fresh();
        return f == null ? -1 : f.meanPrecip(System.currentTimeMillis(), PRECIP_HOURS);
    }

    // the next-hours window, worked out once per forecast and hour
    private static WeatherForecast slotsOf;
    private static int slotsHour = Integer.MIN_VALUE;
    private static int[][] slots = new int[0][];

    /** Next-hours slots as {local hour, probability %} from the current hour, empty when none or stale. Never blocks. */
    public static synchronized int[][] getCachedPrecipSlots() {
        WeatherForecast f = fresh();
        if (f == null) return new int[0][];
        long now = System.currentTimeMillis();
        int hour = f.hourIndexAt(now);
        if (f != slotsOf || hour != slotsHour) {
            slotsOf = f;
            slotsHour = hour;
            slots = f.precipSlots(now, PRECIP_HOURS);
        }
        return slots;
    }

    /**
     * The last fetched outside temperature (°C), or NaN if none has been fetched yet or the cached value is older than
     * an hour. Never blocks.
     */
    public static double getCached() {
        WeatherForecast f = fresh();
        return f == null ? Double.NaN : f.tempC;
    }

    /**
     * For the weather card: {@link #STATUS_READY} with a forecast to show, else why there is none ([hasLocation]:
     * whether the car has a position now).
     */
    public static int widgetStatus(boolean hasLocation) {
        if (getCachedForecast() != null) return STATUS_READY;
        if (!hasLocation) return STATUS_NO_LOCATION;
        if (failures > 0 && !fetchInFlight.get()) return STATUS_UNAVAILABLE;
        return STATUS_LOADING;
    }

    // ── refreshing ───────────────────────────────────────────────────────────────────────────

    /**
     * Kick a background refresh if the cache is 10 min old and no fetch is already running. Returns immediately. Safe
     * to call every poll.
     *
     * @param lat last-known latitude  (parked car doesn't move, so last-known is fine)
     * @param lon last-known longitude
     */
    public static void refreshAsync(final double lat, final double lon) {
        kick(lat, lon, WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS, WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS, false,
                "poll");
    }

    /**
     * The weather card is shown: refresh every 20 min, or once the car moved 5 km (not within 10 min of the last
     * fetch), with the air quality hourly while [withAir] (lv2-aqi: the owner hasn't hidden it; off, no air quality is
     * asked for, and the next call with it on fetches it once it is due). Returns immediately; call it only while the
     * card is in sight.
     */
    public static void refreshForWidget(final double lat, final double lon, boolean withAir) {
        if (withAir != cardAir) {
            cardAir = withAir;
            logger.info(withAir ? "Weather: air quality on for the card again" : "Weather: air quality hidden on the card; not fetched");
        }
        kick(lat, lon, WeatherRefreshPolicy.WIDGET_MAX_AGE_MS, WeatherRefreshPolicy.WIDGET_MOVED_FLOOR_MS, withAir, "card");
    }

    /** lv2-aqi: the card's last air quality choice, for the log. */
    private static volatile boolean cardAir = true;

    private static void kick(double lat, double lon, long maxAgeMs, long movedFloorMs, boolean withAir, String who) {
        if (!WeatherRefreshPolicy.usable(lat, lon)) return; // no location yet
        long now = System.currentTimeMillis();
        boolean forecastDue = forecastDue(lat, lon, now, maxAgeMs, movedFloorMs);
        boolean airDue = airDue(withAir, lat, lon, now);
        if (!forecastDue && !airDue) return; // fresh enough
        if (!fetchInFlight.compareAndSet(false, true)) return; // one fetch at a time
        try {
            com.overdrive.app.daemon.DaemonThreads.start("weather-fetch",
                    com.overdrive.app.daemon.DaemonThreads.Work.CLOUD, () -> {
                        try {
                            FETCH_LOCK.lock();
                            try {
                                long at = System.currentTimeMillis();
                                if (forecastDue(lat, lon, at, maxAgeMs, movedFloorMs)) fetchForecast(lat, lon, WEATHER_CLIENT, who);
                                if (airDue(withAir, lat, lon, at)) fetchAir(lat, lon);
                            } finally {
                                FETCH_LOCK.unlock();
                            }
                        } finally {
                            fetchInFlight.set(false);
                        }
                    });
        } catch (Throwable t) {
            fetchInFlight.set(false);
            logger.debug("weather fetch not started: " + t);
        }
    }

    private static boolean forecastDue(double lat, double lon, long now, long maxAgeMs, long movedFloorMs) {
        WeatherForecast f = current();
        return WeatherRefreshPolicy.forecastDue(f == null ? 0L : f.fetchedAtMs,
                f == null ? Double.NaN : f.lat, f == null ? Double.NaN : f.lon,
                lat, lon, now, maxAgeMs, movedFloorMs, lastFailureAtMs, failures);
    }

    private static boolean airDue(boolean wanted, double lat, double lon, long now) {
        WeatherAir a = air;
        return WeatherRefreshPolicy.airDue(wanted, a == null ? 0L : a.fetchedAtMs, a == null ? Double.NaN : a.lat,
                a == null ? Double.NaN : a.lon, lat, lon, now, airLastFailureAtMs, airFailures);
    }

    /**
     * Synchronous fetch — for callers already off the hot path (e.g. ABRP's own upload thread). Updates the shared
     * cache. Returns the fetched value, or the existing cache (possibly NaN) on failure. Bounded to a few seconds.
     */
    public static double fetchNow(double lat, double lon) {
        if (!WeatherRefreshPolicy.usable(lat, lon)) return getCached();
        long now = System.currentTimeMillis();
        // Serve fresh cache without a network round-trip.
        if (!forecastDue(lat, lon, now, WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS,
                WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS)) {
            return getCached();
        }
        try {
            // a background fetch already out answers for us; waiting for it stays within the caller's budget
            if (!FETCH_LOCK.tryLock(3, TimeUnit.SECONDS)) return getCached();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return getCached();
        }
        try {
            if (forecastDue(lat, lon, System.currentTimeMillis(), WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS,
                    WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS)) {
                // Chain selector (proxy → direct) rather than a frozen proxy: a tailnet-only Tailscale listener would
                // otherwise block the fetch while probing healthy, and weather's 3s budget can't afford it.
                fetchForecast(lat, lon, WEATHER_FAST_CLIENT, "sync");
            }
        } finally {
            FETCH_LOCK.unlock();
        }
        return getCached(); // fresh, stale cache or NaN
    }

    /** One forecast request for the rounded point; the cache and the disk copy on success. Call under FETCH_LOCK. */
    private static boolean fetchForecast(double lat, double lon, OkHttpClient client, String who) {
        double rl = WeatherRefreshPolicy.round2(lat), ro = WeatherRefreshPolicy.round2(lon);
        long started = System.currentTimeMillis();
        try {
            JSONObject root = get(client, String.format(Locale.US, FORECAST_URL, rl, ro));
            WeatherForecast f = root != null ? WeatherForecast.parse(root, rl, ro, System.currentTimeMillis()) : null;
            if (f == null) {
                failed(false, "no forecast in the reply");
                return false;
            }
            setForecast(f);
            failures = 0;
            // no position in the log: the forecast's own figures and who asked
            logger.info(String.format(Locale.US, "Weather: forecast for %s, %.1f°C code %d, %d h, %d d, in %d ms",
                    who, f.tempC, f.code, f.hourAtMs.length, f.dayStartMs.length, System.currentTimeMillis() - started));
            saveDisk();
            return true;
        } catch (Exception e) {
            failed(false, e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : ""));
            return false;
        }
    }

    private static void fetchAir(double lat, double lon) {
        double rl = WeatherRefreshPolicy.round2(lat), ro = WeatherRefreshPolicy.round2(lon);
        try {
            JSONObject root = get(WEATHER_CLIENT, String.format(Locale.US, AIR_URL, rl, ro));
            WeatherAir a = root != null ? WeatherAir.parse(root, rl, ro, System.currentTimeMillis()) : null;
            if (a == null) {
                failed(true, "no air quality in the reply");
                return;
            }
            air = a;
            airFailures = 0;
            logger.info("Weather: air quality for the card, US AQI " + a.usAqi);
            saveDisk();
        } catch (Exception e) {
            failed(true, e.getClass().getSimpleName());
        }
    }

    /** GET [url] as JSON, or null for a refused or oversized reply. */
    private static JSONObject get(OkHttpClient client, String url) throws Exception {
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                logger.debug("weather: HTTP " + response.code());
                return null;
            }
            if (body.contentLength() > MAX_BODY) return null;
            String s = body.string();
            return s.length() > MAX_BODY ? null : new JSONObject(s);
        }
    }

    private static void failed(boolean isAir, String why) {
        long now = System.currentTimeMillis();
        if (isAir) {
            airFailures = Math.min(airFailures + 1, 30);
            airLastFailureAtMs = now;
        } else {
            failures = Math.min(failures + 1, 30);
            lastFailureAtMs = now;
        }
        int n = isAir ? airFailures : failures;
        String line = "Weather: " + (isAir ? "air quality" : "forecast") + " fetch failed (" + why + "), " + n
                + " in a row; next try in " + WeatherRefreshPolicy.backoffMs(n) / 60_000L + " min";
        // the first of a run at info, the rest quietly
        if (n == 1) logger.info(line); else logger.debug(line);
    }

    private static void setForecast(WeatherForecast f) {
        conditions = f.code != WeatherForecast.NONE
                ? new Conditions(f.code, f.cloudPct / 100.0, f.visibilityM, f.windKmh, f.fetchedAtMs) : null;
        forecast = f;
    }

    // ── the disk copy: survives a daemon restart ─────────────────────────────────────────────

    private static void loadDisk() {
        synchronized (DISK_LOCK) {
            if (diskLoaded) return;
            // diskLoaded is set once the file is read: a second caller waits here for it rather than see none
            try {
                File file = new File(com.overdrive.app.util.ScratchRoot.path(CACHE_FILE));
                if (!file.isFile() || file.length() > MAX_BODY) return;
                JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()),
                        StandardCharsets.UTF_8));
                WeatherForecast f = WeatherForecast.fromJson(o.optJSONObject("forecast"));
                if (f != null && forecast == null) setForecast(f);
                WeatherAir a = WeatherAir.fromJson(o.optJSONObject("air"));
                if (a != null && air == null) air = a;
            } catch (Throwable t) {
                logger.debug("weather cache unreadable: " + t);
            } finally {
                diskLoaded = true;
            }
        }
    }

    private static void saveDisk() {
        try {
            JSONObject o = new JSONObject().put("v", 1);
            WeatherForecast f = forecast;
            WeatherAir a = air;
            if (f != null) o.put("forecast", f.toJson());
            if (a != null) o.put("air", a.toJson());
            File file = new File(com.overdrive.app.util.ScratchRoot.path(CACHE_FILE));
            File tmp = new File(file.getPath() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(file)) {
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            logger.debug("weather cache not written: " + t);
        }
    }

    // ---- Assistant forecast ----

    /**
     * Current conditions plus today's high/low for the assistant, or {@code available:false}. Synchronous and bounded
     * like {@link #fetchNow} — call it off the hot path. Served from the one cache; re-fetches when it is 10 min old or
     * the car has moved more than ~5 km.
     */
    public static JSONObject forecast(double lat, double lon) {
        try {
            if (!WeatherRefreshPolicy.usable(lat, lon)) {
                return new JSONObject().put("available", false).put("reason", "no_location");
            }
            long now = System.currentTimeMillis();
            WeatherForecast f = current();
            if (f == null || WeatherRefreshPolicy.due(f.fetchedAtMs, f.lat, f.lon, lat, lon, now,
                    WeatherRefreshPolicy.ASSISTANT_MAX_AGE_MS, WeatherRefreshPolicy.ASSISTANT_MOVED_FLOOR_MS)) {
                // The assistant shares the same failure backoff as the other forecast callers.
                if (forecastDue(lat, lon, now, WeatherRefreshPolicy.ASSISTANT_MAX_AGE_MS,
                        WeatherRefreshPolicy.ASSISTANT_MOVED_FLOOR_MS)
                        && FETCH_LOCK.tryLock(8, TimeUnit.SECONDS)) {
                    try {
                        if (forecastDue(lat, lon, System.currentTimeMillis(), WeatherRefreshPolicy.ASSISTANT_MAX_AGE_MS,
                                WeatherRefreshPolicy.ASSISTANT_MOVED_FLOOR_MS)) {
                            fetchForecast(lat, lon, WEATHER_CLIENT, "assistant");
                        }
                    } finally {
                        FETCH_LOCK.unlock();
                    }
                }
                f = current();
                // a failed refresh may still leave an answer within the hour, for a place nearby (the age from
                // now, after the fetch: a fresh one is stamped later than the start of this call)
                long age = f == null ? 0L : System.currentTimeMillis() - f.fetchedAtMs;
                if (f != null && (age > STALE_MS || age < -STALE_MS
                        || WeatherRefreshPolicy.km(f.lat, f.lon, lat, lon) > WeatherRefreshPolicy.MOVED_KM)) {
                    f = null;
                }
            }
            if (f == null || Double.isNaN(f.tempC)) {
                return new JSONObject().put("available", false).put("reason", "fetch_failed");
            }
            JSONObject out = new JSONObject()
                    .put("available", true)
                    .put("source", "open-meteo")
                    .put("temperatureC", f.tempC)
                    .put("humidityPct", f.humidityPct == WeatherForecast.NONE ? -1 : f.humidityPct)
                    .put("conditions", describeCode(f.code == WeatherForecast.NONE ? -1 : f.code));
            // JSON has no NaN: a figure Open-Meteo left out is left out here too
            if (!Double.isNaN(f.feelsC)) out.put("feelsLikeC", f.feelsC);
            if (!Double.isNaN(f.precipMm)) out.put("precipitationMm", f.precipMm);
            if (!Double.isNaN(f.windKmh)) out.put("windKph", f.windKmh);
            long ageMin = (now - f.fetchedAtMs) / 60_000L;
            if (ageMin >= 15) out.put("ageMinutes", ageMin);
            int today = Math.max(0, f.dayIndexAt(now));
            if (today < f.dayStartMs.length) out.put("today", day(f, today));
            if (today + 1 < f.dayStartMs.length) out.put("tomorrow", day(f, today + 1));
            return out;
        } catch (Exception e) {
            logger.debug("weather forecast failed: " + e.getMessage());
            try {
                return new JSONObject().put("available", false).put("reason", "fetch_failed");
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    private static JSONObject day(WeatherForecast f, int i) throws Exception {
        JSONObject out = new JSONObject();
        out.put("date", f.localDate(i));
        if (!Float.isNaN(f.dayHighC[i])) out.put("highC", (double) f.dayHighC[i]);
        if (!Float.isNaN(f.dayLowC[i])) out.put("lowC", (double) f.dayLowC[i]);
        if (f.dayPrecipPct[i] != WeatherForecast.NONE) out.put("precipitationProbabilityPct", f.dayPrecipPct[i]);
        return out;
    }

    /** WMO weather codes as Open-Meteo documents them; unknown stays numeric-free. */
    static String describeCode(int code) {
        switch (code) {
            case 0: return "clear sky";
            case 1: return "mainly clear";
            case 2: return "partly cloudy";
            case 3: return "overcast";
            case 45: case 48: return "fog";
            case 51: case 53: case 55: return "drizzle";
            case 56: case 57: return "freezing drizzle";
            case 61: return "light rain";
            case 63: return "rain";
            case 65: return "heavy rain";
            case 66: case 67: return "freezing rain";
            case 71: return "light snow";
            case 73: return "snow";
            case 75: return "heavy snow";
            case 77: return "snow grains";
            case 80: case 81: case 82: return "rain showers";
            case 85: case 86: return "snow showers";
            case 95: return "thunderstorm";
            case 96: case 99: return "thunderstorm with hail";
            default: return "unknown";
        }
    }
}
