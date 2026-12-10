package com.overdrive.app.weather;

import org.json.JSONObject;

/**
 * Air quality at a point from Open-Meteo's air-quality API: PM2.5 (µg/m³) and the US and European AQI. Immutable;
 * unknown values are NaN or {@link WeatherForecast#NONE}.
 */
public final class WeatherAir {
    public final double lat, lon;
    public final long fetchedAtMs;
    public final double pm25;
    public final int usAqi;
    public final int euAqi;

    WeatherAir(double lat, double lon, long fetchedAtMs, double pm25, int usAqi, int euAqi) {
        this.lat = lat;
        this.lon = lon;
        this.fetchedAtMs = fetchedAtMs;
        this.pm25 = pm25;
        this.usAqi = usAqi;
        this.euAqi = euAqi;
    }

    /** The current air in an air-quality reply, or null for an error or an empty one. */
    public static WeatherAir parse(JSONObject root, double lat, double lon, long fetchedAtMs) {
        if (root == null || root.optBoolean("error", false)) return null;
        JSONObject c = root.optJSONObject("current");
        if (c == null) return null;
        double pm = number(c.opt("pm2_5"), 0, 2000);
        int us = whole(c.opt("us_aqi"), 0, 1000);
        int eu = whole(c.opt("european_aqi"), 0, 1000);
        if (Double.isNaN(pm) && us == WeatherForecast.NONE && eu == WeatherForecast.NONE) return null;
        return new WeatherAir(lat, lon, fetchedAtMs, pm, us, eu);
    }

    public JSONObject toJson() throws org.json.JSONException {
        JSONObject o = new JSONObject().put("lat", lat).put("lon", lon).put("at", fetchedAtMs)
                .put("us", usAqi).put("eu", euAqi);
        if (!Double.isNaN(pm25)) o.put("pm", pm25);
        return o;
    }

    public static WeatherAir fromJson(JSONObject o) {
        if (o == null || !o.has("at")) return null;
        try {
            return new WeatherAir(o.getDouble("lat"), o.getDouble("lon"), o.getLong("at"),
                    o.has("pm") ? o.optDouble("pm", Double.NaN) : Double.NaN,
                    o.optInt("us", WeatherForecast.NONE), o.optInt("eu", WeatherForecast.NONE));
        } catch (Exception e) {
            return null;
        }
    }

    private static double number(Object o, double min, double max) {
        if (!(o instanceof Number)) return Double.NaN;
        double v = ((Number) o).doubleValue();
        return Double.isNaN(v) || v < min || v > max ? Double.NaN : v;
    }

    private static int whole(Object o, int min, int max) {
        double v = number(o, min, max);
        return Double.isNaN(v) ? WeatherForecast.NONE : (int) Math.round(v);
    }
}
