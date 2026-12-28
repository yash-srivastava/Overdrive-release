package com.overdrive.app.navmap.nav;

import com.overdrive.app.voice.TripBriefingAsk;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * The map apps a destination is handed to, the order they are tried in and the VIEW link each one
 * is given. Voice navigation starts the link from the daemon; the destination card starts it from
 * the app. Both build it here, so a place opens the same way. Pure JVM.
 */
public final class NavApps {

    public static final String GOOGLE_MAPS = "com.google.android.apps.maps";
    public static final String WAZE = "com.waze";
    public static final String TELENAV = "com.telenav.app.arp";
    // The car's built-in map starts a route from a geo: link with coordinates only.
    public static final String CAR_MAP = "com.neusoft.na.navigation";
    public static final String CAR_MAP_ACTIVITY = "com.neusoft.na.mots.MainActivity";

    // App ids, as voice navigation names the maps.
    public static final String APP_OVERDRIVE = "overdrive";
    public static final String APP_GOOGLE = "google";
    public static final String APP_WAZE = "waze";
    public static final String APP_TELENAV = "telenav";
    public static final String APP_CAR = "car";
    /** The plain geo: link, for whatever map app answers it. */
    public static final String APP_GEO = "geo";

    private NavApps() {
    }

    /** URL-encoded with %20 for spaces; the result never contains a quote, so it is safe in '…'. */
    public static String encode(String text) {
        try {
            return URLEncoder.encode(text, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    /** "lat,lng" with six decimals, as every link carries it. */
    public static String coords(double lat, double lng) {
        return String.format(Locale.US, "%.6f,%.6f", lat, lng);
    }

    // Re-packaged builds also match.
    public static boolean isGoogleMaps(String pkg) {
        return pkg != null && !pkg.isEmpty() && ("." + pkg + ".").contains(".apps.maps.");
    }

    /**
     * The VIEW link {@code pkg} is given; {@code pkg} null is the generic geo: handler. With NaN
     * coordinates the label is sent as text for the app's own search.
     */
    public static String uriFor(String pkg, String label, double lat, double lng) {
        String coords = !Double.isNaN(lat) && !Double.isNaN(lng) ? coords(lat, lng) : null;
        if (isGoogleMaps(pkg)) { // re-packaged builds take the same URI
            return "google.navigation:q=" + (coords != null ? coords : encode(label));
        }
        if (WAZE.equals(pkg)) {
            return coords != null
                    ? "https://waze.com/ul?ll=" + coords + "&navigate=yes"
                    : "https://waze.com/ul?q=" + encode(label) + "&navigate=yes";
        }
        return coords != null
                ? "geo:" + coords + "?q=" + coords + "(" + encode(label) + ")"
                : "geo:0,0?q=" + encode(label);
    }

    /** The name a package is called by in messages. */
    public static String appName(String pkg) {
        if (isGoogleMaps(pkg)) return "Google Maps";
        if (WAZE.equals(pkg)) return "Waze";
        if (TELENAV.equals(pkg)) return "Telenav";
        if (CAR_MAP.equals(pkg)) return "the car's map";
        return "the map app";
    }

    /** The package of an app id; null for OverDrive's own map, the geo: link and unknown ids. */
    public static String packageOf(String app) {
        if (APP_GOOGLE.equals(app)) return GOOGLE_MAPS;
        if (APP_WAZE.equals(app)) return WAZE;
        if (APP_TELENAV.equals(app)) return TELENAV;
        if (APP_CAR.equals(app)) return CAR_MAP;
        return null;
    }

    /** The label of an app id; "geo" and unknown ids are "the map app". */
    public static String labelOf(String app) {
        if (APP_OVERDRIVE.equals(app)) return "OverDrive's map";
        if (APP_GOOGLE.equals(app)) return "Google Maps";
        if (APP_WAZE.equals(app)) return "Waze";
        if (APP_TELENAV.equals(app)) return "Telenav";
        if (APP_CAR.equals(app)) return "the car's map";
        return "the map app";
    }

    /**
     * The app ids in the order they are tried when the driver names none: the default navigation
     * app first, then the rest (google, waze, telenav) and the plain geo: link. {@code preferred}
     * is the setting's word for it (the TripBriefingAsk.APP_* values); anything else is
     * OverDrive's map. A new, mutable list.
     */
    public static List<String> appOrder(String preferred) {
        String p = TripBriefingAsk.APP_WAZE.equals(preferred) ? APP_WAZE
                : TripBriefingAsk.APP_GMAPS.equals(preferred) ? APP_GOOGLE
                : TripBriefingAsk.APP_CAR.equals(preferred) ? APP_TELENAV
                : APP_OVERDRIVE;
        List<String> out = new ArrayList<String>();
        out.add(p);
        for (String id : new String[] {APP_GOOGLE, APP_WAZE, APP_TELENAV}) {
            if (!id.equals(p)) out.add(id);
        }
        out.add(APP_GEO);
        return out;
    }

    /**
     * {@link #appOrder} without the apps that cannot take a place here ({@code usable} false: not on
     * the car, or OverDrive's map without a routing key). The geo: link is always kept, last.
     */
    public static List<String> plan(String preferred, Predicate<String> usable) {
        List<String> out = new ArrayList<String>();
        for (String app : appOrder(preferred)) {
            boolean ok;
            try {
                ok = APP_GEO.equals(app) || (usable != null && usable.test(app));
            } catch (RuntimeException e) {
                ok = false;
            }
            if (ok) out.add(app);
        }
        return out;
    }

    /** A known app id the destination card may open. */
    public static boolean isCardApp(String app) {
        return APP_OVERDRIVE.equals(app) || APP_GOOGLE.equals(app) || APP_WAZE.equals(app)
                || APP_TELENAV.equals(app) || APP_GEO.equals(app);
    }

    // Haversine distance in km, Earth radius 6371; NaN when a point is unknown.
    public static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
