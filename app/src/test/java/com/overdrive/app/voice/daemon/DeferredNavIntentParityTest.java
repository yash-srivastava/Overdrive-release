package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.navmap.nav.NavApps;

import org.junit.Test;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The destination card and voice navigation hand a place to a map app with the same links, in the
 * same order. The reference below is VoiceNavigator's code from before the links moved to NavApps,
 * kept verbatim, so any drift shows here.
 */
public class DeferredNavIntentParityTest {

    // ---- Reference: VoiceNavigator before the move (verbatim) ----

    private static String oldEncode(String text) {
        try {
            return URLEncoder.encode(text, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean oldPkgMatchesFragment(String pkg, String fragment) {
        return !pkg.isEmpty() && ("." + pkg + ".").contains("." + fragment + ".");
    }

    private static boolean oldIsGoogleMaps(String pkg) {
        return pkg != null && oldPkgMatchesFragment(pkg, "apps.maps");
    }

    private static String oldUriFor(String pkg, String label, double lat, double lng) {
        boolean has = !Double.isNaN(lat) && !Double.isNaN(lng);
        String coords = has ? String.format(Locale.US, "%.6f,%.6f", lat, lng) : null;
        if (oldIsGoogleMaps(pkg)) {
            return "google.navigation:q=" + (coords != null ? coords : oldEncode(label));
        }
        if ("com.waze".equals(pkg)) {
            return coords != null
                    ? "https://waze.com/ul?ll=" + coords + "&navigate=yes"
                    : "https://waze.com/ul?q=" + oldEncode(label) + "&navigate=yes";
        }
        return coords != null
                ? "geo:" + coords + "?q=" + coords + "(" + oldEncode(label) + ")"
                : "geo:0,0?q=" + oldEncode(label);
    }

    private static String oldAppName(String pkg) {
        if (oldIsGoogleMaps(pkg)) return "Google Maps";
        if ("com.waze".equals(pkg)) return "Waze";
        if ("com.telenav.app.arp".equals(pkg)) return "Telenav";
        if ("com.neusoft.na.navigation".equals(pkg)) return "the car's map";
        return "the map app";
    }

    private static List<String> oldAppOrder(String preferred) {
        String p = "waze".equals(preferred) ? "waze"
                : "gmaps".equals(preferred) ? "google"
                : "car".equals(preferred) ? "telenav"
                : "overdrive";
        List<String> out = new ArrayList<String>();
        out.add(p);
        for (String id : new String[] {"google", "waze", "telenav"}) {
            if (!id.equals(p)) out.add(id);
        }
        out.add("geo");
        return out;
    }

    private static String oldLabelOf(String app) {
        if ("overdrive".equals(app)) return "OverDrive's map";
        if ("google".equals(app)) return "Google Maps";
        if ("waze".equals(app)) return "Waze";
        if ("telenav".equals(app)) return "Telenav";
        if ("car".equals(app)) return "the car's map";
        return "the map app";
    }

    private static double oldDistanceKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    // ---- Inputs ----

    private static final String[] PACKAGES = {
            null, "", "com.google.android.apps.maps", "com.example.apps.maps.automotive", "com.apps.maps",
            "com.google.android.apps.mapsx", "com.waze", "com.waze.beta", "com.telenav.app.arp",
            "com.neusoft.na.navigation", "com.other.nav",
    };
    private static final String[] LABELS = {
            "Home", "Big C 'x' (Chiang Mai)", "12 High St, Auckland", "Caf\u00E9 & Bar #1",
            "\u0E1A\u0E34\u0E4A\u0E01\u0E0B\u0E35", "a+b=c?d/e", "", "100% \"quoted\"",
    };
    private static final double[][] POINTS = {
            {13.7563, 100.5018}, {-36.8485, 174.7633}, {18.7883, 98.9853}, {0.0, -0.0},
            {-89.999999, 179.9999995}, {Double.NaN, Double.NaN}, {Double.NaN, 100.0}, {13.0, Double.NaN},
    };

    @Test
    public void everyLinkIsTheOneVoiceNavigationSent() {
        int checked = 0;
        for (String pkg : PACKAGES) {
            for (String label : LABELS) {
                for (double[] p : POINTS) {
                    String expected = oldUriFor(pkg, label, p[0], p[1]);
                    assertEquals(pkg + "|" + label, expected, NavApps.uriFor(pkg, label, p[0], p[1]));
                    assertEquals(expected, VoiceNavigator.uriFor(pkg, new VoiceNavigator.Place(label, p[0], p[1])));
                    checked++;
                }
            }
        }
        assertEquals(PACKAGES.length * LABELS.length * POINTS.length, checked);
    }

    @Test
    public void knownLinksStayByteForByte() {
        assertEquals("google.navigation:q=13.756300,100.501800",
                NavApps.uriFor(NavApps.GOOGLE_MAPS, "Home", 13.7563, 100.5018));
        assertEquals("google.navigation:q=Big%20C%20Chiang%20Mai",
                NavApps.uriFor("com.example.apps.maps.automotive", "Big C Chiang Mai", Double.NaN, Double.NaN));
        assertEquals("https://waze.com/ul?ll=-36.848500,174.763300&navigate=yes",
                NavApps.uriFor(NavApps.WAZE, "x", -36.8485, 174.7633));
        assertEquals("https://waze.com/ul?q=Big%20C&navigate=yes",
                NavApps.uriFor(NavApps.WAZE, "Big C", Double.NaN, Double.NaN));
        assertEquals("geo:18.788300,98.985300?q=18.788300,98.985300(Big%20C%20%27x%27%20%28Chiang%20Mai%29)",
                NavApps.uriFor(null, "Big C 'x' (Chiang Mai)", 18.7883, 98.9853));
        assertEquals("geo:0,0?q=Big%20C", NavApps.uriFor(null, "Big C", Double.NaN, Double.NaN));
        // The car's map gets the geo: link with coordinates, as voice navigation starts it.
        VoiceNavigator.Place target = new VoiceNavigator.Place("Big C 'x' (Chiang Mai)", 18.7883, 98.9853);
        assertTrue(VoiceNavigator.carMapCommand(target).contains(
                "-d '" + NavApps.uriFor(NavApps.CAR_MAP, target.label, target.lat, target.lng) + "'"));
    }

    @Test
    public void linksNeverCarryAQuoteForTheShell() {
        for (String label : LABELS) {
            for (String pkg : PACKAGES) {
                String uri = NavApps.uriFor(pkg, label, Double.NaN, Double.NaN);
                assertFalse(uri, uri.contains("'"));
                assertFalse(uri, uri.contains(" "));
            }
        }
        assertEquals(oldEncode("a b'c"), NavApps.encode("a b'c"));
        assertEquals("", NavApps.encode(null));
        assertEquals(oldEncode("\u0E1A\u0E34\u0E4A\u0E01\u0E0B\u0E35"),
                VoiceNavigator.encode("\u0E1A\u0E34\u0E4A\u0E01\u0E0B\u0E35"));
    }

    @Test
    public void theOrderAndTheNamesAreVoiceNavigations() {
        for (String preferred : new String[] {null, "", "overdrive", "waze", "gmaps", "car", "WAZE", "x"}) {
            assertEquals(String.valueOf(preferred), oldAppOrder(preferred), NavApps.appOrder(preferred));
            assertEquals(oldAppOrder(preferred), VoiceNavigator.appOrder(preferred));
        }
        for (String app : new String[] {"overdrive", "google", "waze", "telenav", "car", "geo", "other", "", null}) {
            assertEquals(oldLabelOf(app), NavApps.labelOf(app));
            assertEquals(oldLabelOf(app), VoiceNavigator.labelOf(app));
        }
        for (String pkg : PACKAGES) {
            assertEquals(oldAppName(pkg), NavApps.appName(pkg));
            assertEquals(oldIsGoogleMaps(pkg), NavApps.isGoogleMaps(pkg));
        }
        // The order list is a new list each time: voice navigation removes OverDrive's map from it.
        List<String> order = NavApps.appOrder("gmaps");
        order.remove("overdrive");
        assertEquals(Arrays.asList("google", "waze", "telenav", "geo"), NavApps.appOrder("gmaps"));
    }

    @Test
    public void distancesAreUnchanged() {
        for (double[] a : POINTS) {
            for (double[] b : POINTS) {
                double expected = oldDistanceKm(a[0], a[1], b[0], b[1]);
                double actual = NavApps.distanceKm(a[0], a[1], b[0], b[1]);
                if (Double.isNaN(expected)) assertTrue(Double.isNaN(actual));
                else assertEquals(expected, actual, 0.0);
            }
        }
        assertEquals(oldDistanceKm(13.7563, 100.5018, 18.7883, 98.9853),
                VoiceNavigator.distanceKm(13.7563, 100.5018, 18.7883, 98.9853), 0.0);
    }

    @Test
    public void theCardTriesWhatVoiceNavigationWouldTry() {
        // Unnamed voice navigation: the default first, OverDrive's map only with a routing key, an app
        // that is not on the car skipped, the geo: link last.
        assertEquals(Arrays.asList("google", "telenav", "geo"),
                NavApps.plan("gmaps", app -> !"waze".equals(app) && !"overdrive".equals(app)));
        assertEquals(Arrays.asList("overdrive", "waze", "geo"),
                NavApps.plan("overdrive", app -> "overdrive".equals(app) || "waze".equals(app)));
        assertEquals(Arrays.asList("geo"), NavApps.plan("car", app -> false));
        assertEquals(Arrays.asList("geo"), NavApps.plan(null, null));
        assertEquals(Arrays.asList("telenav", "geo"), NavApps.plan("car", app -> {
            if ("google".equals(app)) throw new IllegalStateException("package service down");
            return "telenav".equals(app);
        }));
        // The card opens only these; the car's own map is reached through the geo: link.
        assertTrue(NavApps.isCardApp("overdrive") && NavApps.isCardApp("geo") && NavApps.isCardApp("telenav"));
        assertFalse(NavApps.isCardApp("car"));
        assertFalse(NavApps.isCardApp(null));
        assertEquals(NavApps.GOOGLE_MAPS, NavApps.packageOf("google"));
        assertEquals(NavApps.WAZE, NavApps.packageOf("waze"));
        assertEquals(NavApps.TELENAV, NavApps.packageOf("telenav"));
        assertNull(NavApps.packageOf("overdrive"));
        assertNull(NavApps.packageOf("geo"));
        assertEquals(VoiceNavigator.GOOGLE_MAPS, NavApps.GOOGLE_MAPS);
        assertEquals(VoiceNavigator.CAR_MAP_ACTIVITY, NavApps.CAR_MAP_ACTIVITY);
    }
}
