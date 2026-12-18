package com.overdrive.app.voice.daemon;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Voice navigation in the daemon: a saved OverDrive place by name (Home, Work, …) or a free-text
 * destination. When the driver names a map app, it is used; when none is named, Google Maps is
 * used if installed, else Waze, else Telenav (geocoded), else the generic geo: link. A named map
 * never falls back to another by itself. Text-search apps take the text as is; Telenav needs
 * coordinates, so the destination is geocoded first.
 */
final class VoiceNavigator {

    private static final DaemonLogger logger = DaemonLogger.getInstance("VoiceNav");

    static final String GOOGLE_MAPS = "com.google.android.apps.maps";
    static final String WAZE = "com.waze";
    static final String TELENAV = "com.telenav.app.arp";
    // The car's built-in map answers the geo: query but does not start a route from a plain
    // geo: link, so it is left out of the offered map apps.
    private static final String CAR_BUILTIN_MAP = "com.neusoft.na.navigation";
    static final int MAX_QUERY_CHARS = 200;

    /** The VIEW intent query that lists the map apps on the car. */
    private static final String GEO_QUERY = "geo:0,0?q=x";
    /** A component line: exactly {@code package/activity} after trimming. */
    private static final Pattern COMPONENT =
            Pattern.compile("([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)");
    /** A package that may be started with {@code -p}. */
    private static final Pattern SAFE_PACKAGE = Pattern.compile("[A-Za-z0-9_.]+");
    // The words askMessage uses to tell the assistant to ask the driver; outcome() checks
    // for them so the request log line says result=asked.
    private static final String ASK_DRIVER = "Ask the driver which one to use";

    /** Outcome for the executor: {@code code} is a VoiceIntentExecutor code. */
    static final class Result {
        final String code;
        final String message;

        Result(String code, String message) {
            this.code = code;
            this.message = message;
        }
    }

    /** A resolved place: coordinates when known (saved place or geocoder), else only text. */
    static final class Place {
        final String label;
        final double lat;
        final double lng;

        Place(String label, double lat, double lng) {
            this.label = label;
            this.lat = lat;
            this.lng = lng;
        }

        boolean hasCoordinates() {
            return !Double.isNaN(lat) && !Double.isNaN(lng);
        }
    }

    /** A map app on the car: the package to start and the label the driver is offered. */
    static final class NavApp {
        final String pkg;
        final String label;

        NavApp(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }
    }

    private VoiceNavigator() {
    }

    // ---- Pure (JVM-testable) ----

    static String clean(String query) {
        String q = query == null ? "" : query.trim().replaceAll("\\s+", " ");
        return q.length() > MAX_QUERY_CHARS ? q.substring(0, MAX_QUERY_CHARS) : q;
    }

    /** URL-encoded with %20 for spaces; the result never contains a quote, so it is safe in '…'. */
    static String encode(String text) {
        try {
            return URLEncoder.encode(text, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    /** The VIEW intent URI each app is given; {@code pkg} null is the generic geo: handler. */
    static String uriFor(String pkg, Place place) {
        String coords = place.hasCoordinates()
                ? String.format(Locale.US, "%.6f,%.6f", place.lat, place.lng) : null;
        if (isGoogleMaps(pkg)) { // re-packaged builds take the same URI
            return "google.navigation:q=" + (coords != null ? coords : encode(place.label));
        }
        if (WAZE.equals(pkg)) {
            return coords != null
                    ? "https://waze.com/ul?ll=" + coords + "&navigate=yes"
                    : "https://waze.com/ul?q=" + encode(place.label) + "&navigate=yes";
        }
        return coords != null
                ? "geo:" + coords + "?q=" + coords + "(" + encode(place.label) + ")"
                : "geo:0,0?q=" + encode(place.label);
    }

    static String appName(String pkg) {
        if (isGoogleMaps(pkg)) return "Google Maps";
        if (WAZE.equals(pkg)) return "Waze";
        if (TELENAV.equals(pkg)) return "Telenav";
        return "the map app";
    }

    // Re-packaged builds also match.
    static boolean isGoogleMaps(String pkg) {
        return pkg != null && VoiceAppOpener.pkgMatchesFragment(pkg, "apps.maps");
    }

    // Which map app the driver named: "", google, waze, telenav or other.
    static String mapChoice(String app) {
        String a = VoiceAppOpener.normalize(app);
        if (a.isEmpty()) return "";
        if (a.contains("google")) return "google";
        if (a.contains("waze")) return "waze";
        if (a.contains("telenav")) return "telenav";
        if (a.equals("map") || a.equals("maps")) return "";
        return "other";
    }

    // The package names the geo query resolves to, in order; "com.overdrive.app", "android" and
    // the car's built-in map are left out.
    static List<String> geoPackages(String output) {
        List<String> out = new ArrayList<String>();
        if (output == null) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (String line : output.split("\\r?\\n")) {
            String l = line.trim();
            Matcher m = COMPONENT.matcher(l);
            if (!m.matches()) continue;
            String pkg = m.group(1);
            if ("com.overdrive.app".equals(pkg) || "android".equals(pkg)
                    || CAR_BUILTIN_MAP.equals(pkg)) continue;
            seen.add(pkg);
        }
        out.addAll(seen);
        return out;
    }

    // The map apps on the car, with a label the driver can choose from: the packages the
    // geo query resolves to, plus Telenav when it is installed. Never throws.
    private static List<NavApp> navApps() {
        List<NavApp> out = new ArrayList<NavApp>();
        try {
            List<String> pkgs = geoPackages(runShell(
                    "cmd package query-activities --brief -a android.intent.action.VIEW -d '"
                            + GEO_QUERY + "'"));
            Set<String> known = new LinkedHashSet<String>(pkgs);
            if (installed(TELENAV) && !known.contains(TELENAV)) {
                pkgs.add(TELENAV);
                known.add(TELENAV);
            }
            JSONArray labels = null;
            for (String pkg : pkgs) {
                String label;
                if (!"the map app".equals(appName(pkg))) {
                    label = appName(pkg); // Google Maps, Waze or Telenav
                } else {
                    if (labels == null) {
                        try {
                            labels = com.overdrive.app.launcher.AppLauncher.listLaunchableApps();
                        } catch (Throwable t) {
                            labels = null;
                        }
                    }
                    label = labelFromList(labels, pkg);
                }
                out.add(new NavApp(pkg, label));
            }
        } catch (Throwable t) {
            logger.warn("Voice navigation app list failed: " + t.getMessage());
        }
        return out;
    }

    // The app's label from a {package, label} listing, or the package name when it has none.
    private static String labelFromList(JSONArray apps, String pkg) {
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) continue;
                if (!pkg.equals(app.optString("package"))) continue;
                String label = app.optString("label");
                if (!label.isEmpty() && !label.equals(pkg)) return label;
            }
        }
        return pkg;
    }

    // The failed-result message that lists the map apps and tells the assistant to ask the
    // driver which one to use; the driver then calls nav.go again with that exact name. Just the
    // reason when no app can be listed.
    static String askMessage(String reason, List<String> labels) {
        if (labels == null || labels.isEmpty()) return reason;
        return reason + " No route was started. Map apps on the car: "
                + join(labels)
                + ". " + ASK_DRIVER + ", in the driver's language. Then call nav.go "
                + "again with the same query, media_app set to that name exactly as listed, and "
                + "map_words set to the driver's own words for it.";
    }

    // The failure message for a named map whose place was not found: the reason plus what the
    // assistant should ask the driver.
    static String namedFailure(String reason) {
        return reason + " No route was started. Ask for the town or a more exact name.";
    }

    private static String join(List<String> labels) {
        StringBuilder out = new StringBuilder();
        for (String l : labels) {
            if (out.length() > 0) out.append(", ");
            out.append(l);
        }
        return out.toString();
    }

    // The success message never claims guidance is running.
    static String sentMessage(String label, Place place) {
        return "The destination " + place.label + " was sent to " + label
                + ", which works out the route and starts by itself. Say it is being set up, not "
                + "that guidance has started.";
    }

    // The reason a place could not be found, for the failure message.
    static String notFoundReason(String label) {
        return "The map search did not find " + label + ".";
    }

    // The place an app is given: a saved place with its coordinates when there is one, else
    // the query text without coordinates.
    static Place placeOrText(Place saved, String q) {
        return saved != null ? saved : new Place(q, Double.NaN, Double.NaN);
    }

    // ---- Daemon side ----

    static Result navigate(String query, String app) {
        String q = clean(query);
        String namedChoice = mapChoice(app);
        boolean named = !namedChoice.isEmpty();
        Result r = q.isEmpty()
                ? new Result(VoiceIntentExecutor.UNSUPPORTED, "Where would you like to go?")
                : !named ? unnamed(q)
                : "other".equals(namedChoice)
                        ? namedOther(app, q, "That map app is not on the car or cannot be used by voice.")
                        : namedKnown(namedChoice, app, q);
        logger.info("Voice navigation map=" + namedChoice + " named=" + named
                + " result=" + outcome(r));
        return r;
    }

    // The request log line; the query, place and coordinates stay out of it.
    private static String outcome(Result r) {
        if (VoiceIntentExecutor.DONE.equals(r.code)) return "opened";
        if (VoiceIntentExecutor.FAILED.equals(r.code)
                && r.message != null && r.message.contains(ASK_DRIVER)) return "asked";
        return "failed";
    }

    // No map named: Google Maps if installed, else Waze, else Telenav (geocoded), else the
    // generic geo: link without a package. A saved place keeps its coordinates.
    private static Result unnamed(String q) {
        if (installed(GOOGLE_MAPS)) return launchWithText(GOOGLE_MAPS, "Google Maps", placeFor(q));
        if (installed(WAZE)) return launchWithText(WAZE, "Waze", placeFor(q));
        if (installed(TELENAV)) return viaTelenav(q);
        return launchWithText(null, "the map app", placeFor(q));
    }

    // A named map that is not one of the known ones, or a known one that is not installed:
    // it is looked up among the map apps on the car, and a hit is used; no hit is a failure with
    // the ask message for the given reason.
    private static Result namedOther(String app, String q, String missReason) {
        List<NavApp> apps = navApps();
        String label = null;
        String pkg = null;
        try {
            JSONArray list = new JSONArray();
            for (NavApp a : apps) list.put(new JSONObject().put("package", a.pkg).put("label", a.label));
            JSONObject hit = VoiceAppOpener.match(app, list);
            if (hit != null) {
                pkg = hit.optString("package");
                label = hit.optString("label");
            }
        } catch (Throwable t) {
            pkg = null;
        }
        if (pkg != null) {
            if (TELENAV.equals(pkg)) return viaTelenav(q);
            return launchWithText(pkg, label, placeFor(q));
        }
        return new Result(VoiceIntentExecutor.FAILED, askMessage(missReason, labels(apps)));
    }

    // A named known map (google, waze or telenav); it never falls back to another app by
    // itself. When the named app is not installed, the driver's words are looked up among the
    // map apps on the car (a listed label can read as a known choice).
    private static Result namedKnown(String choice, String app, String q) {
        if ("google".equals(choice)) {
            if (installed(GOOGLE_MAPS)) {
                return launchWithText(GOOGLE_MAPS, "Google Maps", placeFor(q));
            }
            return namedOther(app, q, "Google Maps is not on the car.");
        }
        if ("waze".equals(choice)) {
            if (installed(WAZE)) {
                return launchWithText(WAZE, "Waze", placeFor(q));
            }
            return namedOther(app, q, "Waze is not on the car.");
        }
        if ("telenav".equals(choice)) {
            if (installed(TELENAV)) return viaTelenav(q);
            return namedOther(app, q, "Telenav is not on the car.");
        }
        return namedOther(app, q, "That map app is not on the car or cannot be used by voice.");
    }

    private static List<String> labels(List<NavApp> apps) {
        List<String> out = new ArrayList<String>();
        for (NavApp a : apps) out.add(a.label);
        return out;
    }

    // The one launch path for Google Maps, Waze and any other text-search map app: the
    // original text is sent as is (the app has its own search). pkg null is the generic geo:
    // link with no package, the fallback when no map app is installed.
    private static Result launchWithText(String pkg, String label, Place place) {
        if (pkg != null && !SAFE_PACKAGE.matcher(pkg).matches()) {
            return new Result(VoiceIntentExecutor.FAILED, "That map app cannot be used for navigation by voice.");
        }
        String uri = uriFor(pkg, place);
        String cmd = pkg == null
                ? "am start -a android.intent.action.VIEW -f 0x10000000 -d '" + uri + "'"
                : "am start -a android.intent.action.VIEW -f 0x10000000 -d '" + uri + "' -p " + pkg;
        String output = runShell(cmd);
        // am exits 0 even when nothing resolves the intent; its output says so.
        boolean ok = output != null && !output.contains("Error");
        logger.info("Voice navigation via " + (pkg == null ? "geo:" : pkg) + ": ok=" + ok);
        if (!ok) {
            return new Result(VoiceIntentExecutor.FAILED,
                    pkg == null ? "No navigation app is installed." : label + " did not start.");
        }
        return new Result(VoiceIntentExecutor.DONE, sentMessage(label, place));
    }

    /** A saved place by name ("home", "Work", …), else null. */
    private static Place savedPlace(String query) {
        try {
            for (com.overdrive.app.surveillance.SafeLocation zone
                    : com.overdrive.app.surveillance.SafeLocationManager.getInstance().getZones()) {
                String name = zone.getName();
                if (name != null && name.trim().equalsIgnoreCase(query)) {
                    return new Place(name.trim(), zone.getLatitude(), zone.getLongitude());
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // The place an app is given: the saved place with its coordinates when there is one, else
    // the query text without coordinates.
    private static Place placeFor(String q) {
        return placeOrText(savedPlace(q), q);
    }

    /** Telenav routes only to coordinates: a saved place keeps its coordinates, else the query is geocoded. */
    private static Result viaTelenav(String q) {
        MapTarget r = resolveForMap(q);
        if (r.failure != null) {
            return new Result(VoiceIntentExecutor.FAILED, namedFailure(r.failure.message));
        }
        Place target = r.target;
        try {
            JSONObject body = new JSONObject()
                    .put("name", target.label)
                    .put("lat", target.lat)
                    .put("lng", target.lng)
                    .put("formattedAddress", target.label);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            com.overdrive.app.server.TelenavDebugApiHandler.handle(
                    "POST", "/api/telenav/navigate", body.toString(), out);
            JSONObject reply = jsonBody(out.toString("UTF-8"));
            boolean ok = reply != null && reply.optBoolean("success", false);
            logger.info("Voice navigation via Telenav: ok=" + ok
                    + (reply != null && reply.optBoolean("queued", false) ? " (queued, car off)" : ""));
            if (!ok) return new Result(VoiceIntentExecutor.FAILED, "Telenav did not start the route.");
            if (reply.optBoolean("queued", false)) {
                return new Result(VoiceIntentExecutor.DONE,
                        "The route to " + target.label + " will be offered when the car starts.");
            }
            return new Result(VoiceIntentExecutor.DONE, "Navigating to " + target.label + " in Telenav.");
        } catch (Throwable t) {
            logger.warn("Voice navigation via Telenav failed: " + t.getMessage());
            return new Result(VoiceIntentExecutor.FAILED, "Telenav did not start the route.");
        }
    }

    // The place for a query: a saved place by name keeps its coordinates, else the geocoded place.
    // failure is set when the place was not found or the search could not be reached.
    static final class MapTarget {
        final Result failure;
        final Place target;
        final String code;

        MapTarget(Result failure, Place target, String code) {
            this.failure = failure;
            this.target = target;
            this.code = code;
        }
    }

    private static MapTarget resolveForMap(String q) {
        Place saved = savedPlace(q);
        MapTarget r;
        if (saved != null) {
            r = new MapTarget(null, saved, "saved");
        } else {
            Place target = geocode(q);
            if (target == null || !target.hasCoordinates()) {
                // A transport failure is a dead network, not a missing place.
                com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError err =
                        com.overdrive.app.navmap.nav.ForwardGeocoder.INSTANCE.getLastError();
                if (err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.TIMEOUT
                        || err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.NETWORK) {
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            "The map search could not be reached."), null, "search_failed");
                } else {
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            notFoundReason(q)), null, "not_found");
                }
            } else {
                r = new MapTarget(null, target, "found");
            }
        }
        logger.info("Voice navigation place: " + r.code); // never the place
        return r;
    }

    private static Place geocode(String query) {
        try {
            double[] fix = currentFix();
            double lat = fix[0];
            double lng = fix[1];
            java.util.List<com.overdrive.app.navmap.nav.SearchResult> hits =
                    com.overdrive.app.navmap.nav.ForwardGeocoder.INSTANCE.search(query, 1,
                            Double.isNaN(lat) ? null : lat, Double.isNaN(lng) ? null : lng);
            if (hits == null || hits.isEmpty()) return null;
            com.overdrive.app.navmap.nav.SearchResult hit = hits.get(0);
            String label = hit.getLabel();
            String secondary = hit.getSecondary(); // a brand name alone can be far off; keep the qualifier
            if (secondary != null && !secondary.isEmpty()) label = label + ", " + secondary;
            return new Place(label, hit.getLat(), hit.getLng());
        } catch (Throwable t) {
            logger.warn("Voice navigation geocode failed: " + t.getMessage());
            return null;
        }
    }

    // The current GPS fix as {lat, lng}; NaN when there is no fix.
    private static double[] currentFix() {
        double lat = Double.NaN;
        double lng = Double.NaN;
        try {
            com.overdrive.app.monitor.GpsMonitor.GpsFixSnapshot fix =
                    com.overdrive.app.monitor.GpsMonitor.getInstance().getFixSnapshot();
            if (fix != null && fix.hasLocation()) {
                lat = fix.latitude;
                lng = fix.longitude;
            }
        } catch (Throwable ignored) {
        }
        return new double[] {lat, lng};
    }

    static boolean installed(String pkg) {
        try {
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) return false;
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static JSONObject jsonBody(String http) {
        if (http == null) return null;
        int split = http.indexOf("\r\n\r\n");
        String body = split >= 0 ? http.substring(split + 4) : http;
        try {
            return new JSONObject(body.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** {@code sh -c} as the daemon (uid 2000, which may start activities); output, or null on failure. */
    static String runShell(String cmd) {
        String output = com.overdrive.app.server.VehicleControlApiHandler.runShellCapture(cmd, 5000, 16 * 1024);
        return output;
    }
}
