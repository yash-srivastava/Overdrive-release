package com.overdrive.app.weather;

/**
 * When core asks Open-Meteo again, per caller, and the point it asks for. Pure (times and places come in), so the
 * rules are tested on a plain JVM.
 *
 * <p>Privacy: only the point rounded to two decimals (about 1 km) is ever sent, with no identifier.
 */
final class WeatherRefreshPolicy {
    private WeatherRefreshPolicy() {}

    static final long MIN = 60_000L;
    static final long HOUR = 60 * MIN;

    /** The automations, ABRP, Trip Briefing and Custom Layouts: their 10 min cache, as before. */
    static final long AUTOMATION_MAX_AGE_MS = 10 * MIN;
    /** The home's weather card: every 20 min while it is shown... */
    static final long WIDGET_MAX_AGE_MS = 20 * MIN;
    /** ...or once the car is [MOVED_KM] from where it was asked, but never within 10 min of the last fetch. */
    static final long WIDGET_MOVED_FLOOR_MS = 10 * MIN;
    /** The assistant: its 10 min cache, or a move (asked by the driver, so a minute apart at least). */
    static final long ASSISTANT_MAX_AGE_MS = 10 * MIN;
    static final long ASSISTANT_MOVED_FLOOR_MS = MIN;
    static final double MOVED_KM = 5.0;
    /** Air quality: Open-Meteo has it hourly. */
    static final long AIR_MAX_AGE_MS = 60 * MIN;
    /** Air quality older than this is not shown. */
    static final long AIR_SHOW_MAX_AGE_MS = 3 * HOUR;
    /** After failures: 2, 4, 8, 16, then 20 min between attempts. */
    static final long BACKOFF_FIRST_MS = 2 * MIN;
    static final long BACKOFF_MAX_MS = 20 * MIN;
    /** A forecast this old is not shown at all; the disk cache carries one over a restart up to this age. */
    static final long SHOW_MAX_AGE_MS = 24 * HOUR;

    /** [deg] rounded to two decimals, as sent. */
    static double round2(double deg) {
        return Math.round(deg * 100.0) / 100.0;
    }

    /** Great-circle distance in km (haversine), plenty for "moved more than 5 km". */
    static double km(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * 6371.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /**
     * Whether a fetch made at [fetchedAtMs] for ([atLat], [atLon]) is due again for a caller at ([lat], [lon]) at
     * [now]: it is [maxAgeMs] old, or the car moved more than [MOVED_KM] and it is at least [movedFloorMs] old. A clock
     * that went back makes it due.
     */
    static boolean due(long fetchedAtMs, double atLat, double atLon, double lat, double lon, long now,
                       long maxAgeMs, long movedFloorMs) {
        if (fetchedAtMs <= 0L) return true;
        long age = now - fetchedAtMs;
        if (age < 0L || age >= maxAgeMs) return true;
        return movedFloorMs < maxAgeMs && age >= movedFloorMs && km(atLat, atLon, lat, lon) > MOVED_KM;
    }

    /** Forecast freshness and the shared failure backoff, regardless of the caller. */
    static boolean forecastDue(long fetchedAtMs, double atLat, double atLon, double lat, double lon, long now,
                               long maxAgeMs, long movedFloorMs, long lastFailureAtMs, int failures) {
        return due(fetchedAtMs, atLat, atLon, lat, lon, now, maxAgeMs, movedFloorMs)
                && !backedOff(now, lastFailureAtMs, failures);
    }

    /**
     * lv2-aqi: whether the card's air quality is due at [now]: only while the card shows it ([wanted]: the owner
     * hasn't hidden it), and then when there is none ([airAtMs] 0), it is [AIR_MAX_AGE_MS] old, or it is from 5 km
     * away and [WIDGET_MOVED_FLOOR_MS] old; never while failures back off.
     */
    static boolean airDue(boolean wanted, long airAtMs, double airLat, double airLon, double lat, double lon, long now,
                          long lastFailureAtMs, int failures) {
        if (!wanted) return false;
        return due(airAtMs, airLat, airLon, lat, lon, now, AIR_MAX_AGE_MS, WIDGET_MOVED_FLOOR_MS)
                && !backedOff(now, lastFailureAtMs, failures);
    }

    /** The wait after [failures] failures in a row. */
    static long backoffMs(int failures) {
        if (failures <= 0) return 0L;
        long ms = BACKOFF_FIRST_MS << Math.min(failures - 1, 10);
        return Math.min(ms, BACKOFF_MAX_MS);
    }

    /** True while the wait after [failures] failures, the last at [lastFailureAtMs], still runs at [now]. */
    static boolean backedOff(long now, long lastFailureAtMs, int failures) {
        if (failures <= 0) return false;
        long since = now - lastFailureAtMs;
        return since >= 0L && since < backoffMs(failures);
    }

    /** Whether there is a location to ask for: (0, 0) is "none" on every source. */
    static boolean usable(double lat, double lon) {
        return !(lat == 0.0 && lon == 0.0) && !Double.isNaN(lat) && !Double.isNaN(lon)
                && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180;
    }
}
