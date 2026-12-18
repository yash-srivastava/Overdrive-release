package com.overdrive.app.voice.daemon;

import com.overdrive.app.briefing.daemon.TripBriefingSettings;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.voice.TripBriefingAsk;
import com.overdrive.app.voice.VoiceMapReceiver;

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
 * destination. When the driver names no map, the default navigation app is tried first and the
 * others in turn (Google Maps, Waze, Telenav, then the plain geo: link) when it cannot be used;
 * a far place is confirmed when no other app can take it. A place not found under the driver's
 * words is searched once more under its other name, and a hit that way is always confirmed
 * before it is opened. A named map never falls back to another by itself. Text-search apps take
 * the text as is; Telenav, the car's map and OverDrive's own map need coordinates, so the
 * destination is geocoded first.
 */
final class VoiceNavigator {

    private static final DaemonLogger logger = DaemonLogger.getInstance("VoiceNav");

    static final String GOOGLE_MAPS = "com.google.android.apps.maps";
    static final String WAZE = "com.waze";
    static final String TELENAV = "com.telenav.app.arp";
    // The car's built-in map answers the geo: query and starts a route from a geo: link with
    // coordinates only, so it is offered as a map app but never takes a free-text query.
    static final String CAR_MAP = "com.neusoft.na.navigation";
    static final String CAR_MAP_ACTIVITY = "com.neusoft.na.mots.MainActivity";
    static final int OWN_MAP_MAX_KM = 50;
    // A hit farther than this in a straight line is nobody's destination: it counts as not found.
    static final int MAX_MATCH_KM = 2000;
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
        /** A one-time confirm token for a place that must be confirmed; null otherwise. */
        final String confirmToken;

        Result(String code, String message) {
            this(code, message, null);
        }

        Result(String code, String message, String confirmToken) {
            this.code = code;
            this.message = message;
            this.confirmToken = confirmToken;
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
        if (CAR_MAP.equals(pkg)) return "the car's map";
        return "the map app";
    }

    // Re-packaged builds also match.
    static boolean isGoogleMaps(String pkg) {
        return pkg != null && VoiceAppOpener.pkgMatchesFragment(pkg, "apps.maps");
    }

    // Which map app the driver named: "", google, waze, telenav, overdrive, car or other.
    static String mapChoice(String app) {
        String a = VoiceAppOpener.normalize(app);
        if (a.isEmpty()) return "";
        if (a.contains("google")) return "google";
        if (a.contains("waze")) return "waze";
        if (a.contains("telenav")) return "telenav";
        if (a.contains("overdrive")) return "overdrive";
        // After overdrive, so "overdrive" never reads as the car's map.
        if (a.contains("byd") || a.contains("carmap") || a.contains("carsmap")
                || a.contains("carnavigation") || a.contains("builtin")
                || a.contains("incar") || a.contains("onboard") || a.equals("car")) return "car";
        if (a.equals("map") || a.equals("maps")) return "";
        return "other";
    }

    // The app ids in the order they are tried when no app is named: the default navigation
    // app first, then the rest (google, waze, telenav) and the plain geo: link. The ids are
    // the ones mapChoice uses; the setting's words for them are the TripBriefingAsk.APP_* values.
    static List<String> appOrder(String preferred) {
        String p = TripBriefingAsk.APP_WAZE.equals(preferred) ? "waze"
                : TripBriefingAsk.APP_GMAPS.equals(preferred) ? "google"
                : TripBriefingAsk.APP_CAR.equals(preferred) ? "telenav"
                : "overdrive";
        List<String> out = new ArrayList<String>();
        out.add(p);
        for (String id : new String[] {"google", "waze", "telenav"}) {
            if (!id.equals(p)) out.add(id);
        }
        out.add("geo");
        return out;
    }

    // The label a fallback app is given in a message; "geo" is the plain geo: link. A named map
    // uses the same ids, so the car's map is labelled here too.
    static String labelOf(String app) {
        if ("overdrive".equals(app)) return "OverDrive's map";
        if ("google".equals(app)) return "Google Maps";
        if ("waze".equals(app)) return "Waze";
        if ("telenav".equals(app)) return "Telenav";
        if ("car".equals(app)) return "the car's map";
        return "the map app";
    }

    // The package names the geo query resolves to, in order; "com.overdrive.app" and "android"
    // are left out.
    static List<String> geoPackages(String output) {
        List<String> out = new ArrayList<String>();
        if (output == null) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (String line : output.split("\\r?\\n")) {
            String l = line.trim();
            Matcher m = COMPONENT.matcher(l);
            if (!m.matches()) continue;
            String pkg = m.group(1);
            if ("com.overdrive.app".equals(pkg) || "android".equals(pkg)) continue;
            seen.add(pkg);
        }
        out.addAll(seen);
        return out;
    }

    // Telenav and the car's map cannot search by text, so they depend on the same geocoder as
    // OverDrive's map.
    static boolean needsCoordinates(String pkg) {
        return TELENAV.equals(pkg) || CAR_MAP.equals(pkg);
    }

    // The map apps on the car, with a label the driver can choose from: the packages the
    // geo query resolves to, plus Telenav and the car's map when they are installed. Never
    // throws.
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
            if (installed(CAR_MAP) && !known.contains(CAR_MAP)) {
                pkgs.add(CAR_MAP);
                known.add(CAR_MAP);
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

    // The map apps on the car that take a free-text query (their own search), so a far place
    // can still be reached: the coordinate-only apps (Telenav and the car's map) are left out.
    // Never throws.
    private static List<NavApp> textSearchApps() {
        List<NavApp> out = new ArrayList<NavApp>();
        for (NavApp a : navApps()) {
            if (!needsCoordinates(a.pkg)) out.add(a);
        }
        return out;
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

    // The failure message for a named map whose place was not found or was too far: the
    // reason plus what the assistant should ask the driver.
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

    // Haversine distance in km, Earth radius 6371.
    static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    // NaN (no fix) is not too far; only a known distance beyond the limit is.
    static boolean tooFarForOwnMap(double km) {
        return !Double.isNaN(km) && km > OWN_MAP_MAX_KM;
    }

    // A match this far from the car is nobody's destination, so it is not a match at all; a
    // place exactly at the limit still is, and without a fix (NaN) the distance is unknown and
    // the hit is kept.
    static boolean beyondMatch(double km) {
        return !Double.isNaN(km) && km > MAX_MATCH_KM;
    }

    // The map a confirmed place opens in: the map the driver names with the yes when there is
    // one, else the map that asked for the confirmation.
    static String confirmedMap(String askedMap, String namedChoice) {
        return namedChoice == null || namedChoice.isEmpty() ? askedMap : namedChoice;
    }

    // The other name of the place, cleaned like the query and dropped when it is the same name.
    static String secondName(String query, String alt) {
        String a = clean(alt);
        return a.isEmpty() || a.equalsIgnoreCase(clean(query)) ? "" : a;
    }

    // The second name is searched only after a plain not-found with a different name: a dead
    // network (search_failed), a far place (too_far) or a found or saved place is not retried.
    static boolean triesSecondName(String firstCode, String alt) {
        return "not_found".equals(firstCode) && alt != null && !alt.isEmpty();
    }

    // The am command for OverDrive's own map; the receiver runs in the app process.
    static String overDriveMapCommand(Place target) {
        return "am broadcast -f 0x10000020 -n com.overdrive.app/.voice.VoiceMapReceiver -a "
                + VoiceMapReceiver.ACTION
                + " --es " + VoiceMapReceiver.EXTRA_NAME
                + " '" + encode(target.label) + "'"
                + " --es " + VoiceMapReceiver.EXTRA_LAT + " '"
                + String.format(Locale.US, "%.6f", target.lat) + "'"
                + " --es " + VoiceMapReceiver.EXTRA_LNG + " '"
                + String.format(Locale.US, "%.6f", target.lng) + "'";
    }

    // The receiver sets result code 1 when it started the map; a word boundary keeps 10 out.
    static boolean overDriveMapStarted(String output) {
        return output != null && Pattern.compile("result=1\\b").matcher(output).find();
    }

    // The reason a place was not found, for the failure message.
    static String notFoundReason(String label) {
        return "The map search did not find " + label + ".";
    }

    static String tooFarReason(Place target, double km) {
        return "The closest match is " + target.label + ", about " + Math.round(km) + " km away.";
    }

    // The question a place that must be confirmed is asked with; the distance is left out when
    // it is unknown (no fix).
    static String placeQuestion(Place place, double km) {
        return "The closest match is " + place.label
                + (Double.isNaN(km) ? "" : ", about " + Math.round(km) + " km away")
                + ". Is this the right place? If not, ask for the town or a more exact name.";
    }

    // The place an app is given: a saved place with its coordinates when there is one, else
    // the query text without coordinates.
    static Place placeOrText(Place saved, String q) {
        return saved != null ? saved : new Place(q, Double.NaN, Double.NaN);
    }

    // ---- Daemon side ----

    static Result navigate(String query, String app, String alt, String session, String confirmToken) {
        // A confirmed place opens in the map that asked for it, or in the map the driver names
        // with the yes, without a new search; an unknown, used or expired token is ignored and
        // the call runs as a normal request.
        Confirmed confirmed = takeConfirmed(session, confirmToken);
        if (confirmed != null) {
            Result r = openConfirmed(confirmed, app, session);
            logger.info("Voice navigation confirmed result=" + outcome(r)); // never the place
            return r;
        }
        String q = clean(query);
        String a = secondName(q, alt);
        String namedChoice = mapChoice(app);
        boolean named = !namedChoice.isEmpty();
        Result r = q.isEmpty()
                ? new Result(VoiceIntentExecutor.UNSUPPORTED, "Where would you like to go?")
                : !named ? unnamed(q, a, session)
                : "other".equals(namedChoice)
                        ? namedOther(app, q, a, session, "That map app is not on the car or cannot be used by voice.")
                        : namedKnown(namedChoice, app, q, a, session);
        logger.info("Voice navigation map=" + namedChoice + " named=" + named
                + " result=" + outcome(r));
        return r;
    }

    // The request log line; the query, place and coordinates stay out of it.
    private static String outcome(Result r) {
        if (VoiceIntentExecutor.DONE.equals(r.code)) return "opened";
        if (VoiceIntentExecutor.NEEDS_CONFIRMATION.equals(r.code)) return "confirm";
        if (VoiceIntentExecutor.FAILED.equals(r.code)
                && r.message != null && r.message.contains(ASK_DRIVER)) return "asked";
        return "failed";
    }

    // The one place awaiting a spoken yes: its confirm token, the map that asked for it and the
    // place that was asked about. A newer question replaces the older one; the place and
    // coordinates are never logged.
    private static final Object PENDING_LOCK = new Object();
    private static String pendingToken;
    private static String pendingMap;
    private static Place pendingPlace;
    private static double pendingKm;

    /** A place that must be confirmed (far, or found only under its other name) becomes a
     * question: a one-time token is issued and the place and the asking map are remembered. */
    static Result confirmPlace(String session, String map, MapTarget place) {
        String token = VoiceConfirmations.issue(session, "nav.go", null);
        synchronized (PENDING_LOCK) {
            pendingToken = token;
            pendingMap = map;
            pendingPlace = place.target;
            pendingKm = place.km;
        }
        return new Result(VoiceIntentExecutor.NEEDS_CONFIRMATION,
                placeQuestion(place.target, place.km), token);
    }

    /** The remembered place and the map that asked for it once its token is consumed; else
     * null. The slots are not part of the key: the model may word the query differently, and
     * what opens is the remembered place. */
    static Confirmed takeConfirmed(String session, String confirmToken) {
        if (!VoiceConfirmations.consume(confirmToken, session, "nav.go", null)) return null;
        synchronized (PENDING_LOCK) {
            if (pendingToken == null || !pendingToken.equalsIgnoreCase(confirmToken.trim())) return null;
            Place place = pendingPlace;
            String map = pendingMap;
            double km = pendingKm;
            pendingToken = null;
            pendingMap = null;
            pendingPlace = null;
            pendingKm = Double.NaN;
            logger.info("Voice navigation confirmed place"); // never the place
            return new Confirmed(place, map, km);
        }
    }

    /** The confirmed place and the map that asked for it. */
    static final class Confirmed {
        final Place place;
        final String map;
        final double km;

        Confirmed(Place place, String map, double km) {
            this.place = place;
            this.map = map;
            this.km = km;
        }
    }

    // The map the driver names with the yes, else the map that asked: the place opens in it.
    // The maps that need their package or a routing key are checked before anything starts.
    private static Result openConfirmed(Confirmed c, String app, String session) {
        String map = confirmedMap(c.map, mapChoice(app));
        if (map.equals(c.map)) return openConfirmedIn(c.map, null, c);
        boolean own = ownMapPresent(map);
        NavApp other = own ? null : findNavApp(app);
        String unavailable = unavailableReason(map, own, other);
        if (unavailable != null) {
            // Nothing opened: the same place stays pending for the map that asked first, under
            // a new token. The old one is used up.
            return askAgain(c, unavailable, session);
        }
        logger.info("Voice navigation confirmed place opens in " + map
                + " instead of " + c.map); // never the place
        return openConfirmedIn(map, other, c);
    }

    // True when the named map's own package is on the car; OverDrive's own map is this app, so
    // only its routing key is checked apart.
    private static boolean ownMapPresent(String map) {
        if ("other".equals(map)) return false;
        if ("google".equals(map)) return installed(GOOGLE_MAPS);
        if ("waze".equals(map)) return installed(WAZE);
        if ("telenav".equals(map)) return installed(TELENAV);
        if ("car".equals(map)) return installed(CAR_MAP);
        return true;
    }

    // Why the named map cannot be used at all, or null when it can. {@code own} says whether the
    // named map's own package is on the car; {@code other} is the app found among the car's map
    // apps when it is not.
    private static String unavailableReason(String map, boolean own, NavApp other) {
        if ("overdrive".equals(map)) {
            return overDriveRoutingReady() ? null : "OverDrive's map has no routing key";
        }
        if (own || other != null) return null;
        if ("car".equals(map)) return "the car's map is not on the car";
        if ("google".equals(map)) return "Google Maps is not on the car";
        if ("waze".equals(map)) return "Waze is not on the car";
        if ("telenav".equals(map)) return "Telenav is not on the car";
        return "that map app is not on the car";
    }

    // The place is opened with the named map's own opener, or, when that package is missing, the
    // matching app on the car as the "other" case; the map that asked ({@code other} null) uses
    // its own opener with no availability check.
    private static Result openConfirmedIn(String map, NavApp other, Confirmed c) {
        if ("overdrive".equals(map)) {
            return viaOverDriveMap(new MapTarget(null, c.place, c.km, "confirmed"));
        }
        if (other != null) return openThrough(other.pkg, other.label, c);
        if ("car".equals(map)) return openThrough(CAR_MAP, "the car's map", c);
        if ("telenav".equals(map)) return openThrough(TELENAV, "Telenav", c);
        if ("google".equals(map)) return openThrough(GOOGLE_MAPS, "Google Maps", c);
        return openThrough(WAZE, "Waze", c);
    }

    // Starts the remembered place in the app: Telenav and the car's map take coordinates, the
    // others the text they search themselves.
    private static Result openThrough(String pkg, String label, Confirmed c) {
        if (TELENAV.equals(pkg)) return viaTelenav(c.place);
        if (CAR_MAP.equals(pkg)) {
            return viaCarMap(new MapTarget(null, c.place, c.km, "confirmed"));
        }
        return launchWithText(pkg, label, c.place);
    }

    // Why the named map cannot be used and what to ask. No place or name goes in it.
    static String mapUnusableMessage(String unavailable, String askedLabel) {
        return "The place was not opened: " + unavailable
                + ", and no other map was used. Ask whether to open the place in "
                + askedLabel + " instead; after a clear yes, call nav.go again with the same "
                + "query, the new confirm_token, and media_app and map_words empty.";
    }

    // The named map could not be used: nothing opened, and the same place is asked again for
    // the map that asked first, under a new token.
    static Result askAgain(Confirmed c, String unavailable, String session) {
        String token = confirmPlace(session, c.map,
                new MapTarget(null, c.place, c.km, "confirmed")).confirmToken;
        return new Result(VoiceIntentExecutor.NEEDS_CONFIRMATION,
                mapUnusableMessage(unavailable, labelOf(c.map)), token);
    }

    // Opens the app for the query; null when that app is not on the car.
    interface Opener {
        Result open(String app);
    }

    // Tries the apps in order until one takes the request. The reason is kept from the first
    // app only: its failure message, or "<label> is not on the car." when it returned null. A
    // DONE from a later app is wrapped in insteadMessage; a NEEDS_CONFIRMATION is returned
    // unchanged; a failure or null goes on to the next app. Nothing took it: FAILED with the
    // reason followed by the last app's failure message (not repeated when it is the same).
    static Result openFirst(List<String> order, Opener opener) {
        String reason = null;
        String lastMessage = null;
        for (int i = 0; i < order.size(); i++) {
            String app = order.get(i);
            Result r = opener.open(app);
            if (i == 0) reason = r == null ? labelOf(app) + " is not on the car." : r.message;
            if (r == null) continue;
            if (VoiceIntentExecutor.NEEDS_CONFIRMATION.equals(r.code)) return r;
            if (VoiceIntentExecutor.DONE.equals(r.code)) {
                if (i == 0) return r;
                return new Result(r.code, insteadMessage(reason, labelOf(app), r.message));
            }
            lastMessage = r.message;
        }
        String message = reason == null ? "" : reason;
        if (lastMessage != null && !lastMessage.equals(reason)) message += " " + lastMessage;
        return new Result(VoiceIntentExecutor.FAILED, message);
    }

    // No map named: the default navigation app is tried first, then the others in order. The
    // other name is searched only at the last step, when no text-search app can take the
    // request and a far or not-found place is otherwise lost.
    private static Result unnamed(String q, String alt, String session) {
        String preferred = TripBriefingSettings.load().getDefaultApp();
        logger.info("Voice navigation default app: " + preferred); // never the place
        // The driver's words and the other name are each searched at most once per request.
        MapTarget[] found = new MapTarget[1];
        List<String> order = appOrder(preferred);
        // Without a routing key OverDrive's map is not set up: skip it quietly, as before.
        if (!overDriveRoutingReady()) order.remove("overdrive");
        return openFirst(order, app -> {
            if ("overdrive".equals(app)) {
                if (!overDriveRoutingReady()) {
                    return new Result(VoiceIntentExecutor.FAILED,
                            "OverDrive's own map needs a routing key in its settings.");
                }
                MapTarget r = found[0] != null ? found[0] : (found[0] = resolveForMap(q, alt, true));
                if (r.failure != null) return r.failure;
                return viaOverDriveMap(r);
            }
            if ("google".equals(app)) {
                if (!installed(GOOGLE_MAPS)) return null;
                return launchWithText(GOOGLE_MAPS, "Google Maps", placeFor(q, alt));
            }
            if ("waze".equals(app)) {
                if (!installed(WAZE)) return null;
                return launchWithText(WAZE, "Waze", placeFor(q, alt));
            }
            if ("telenav".equals(app)) {
                if (!installed(TELENAV)) return null;
                // Telenav has no distance limit: a too_far target still has its place and km.
                MapTarget r = found[0] != null ? found[0] : (found[0] = resolveForMap(q, alt, false));
                if (r.failure != null && !"too_far".equals(r.code)) return r.failure;
                return viaTelenav(r.target);
            }
            // geo: the plain geo: link, or a place that no text-search app can take, confirmed
            // when OverDrive's map was too far or the other name was found at the last step.
            if (found[0] != null && "too_far".equals(found[0].code) && textSearchApps().isEmpty()) {
                return confirmPlace(session, "overdrive", found[0]);
            }
            if (found[0] != null && triesSecondName(found[0].code, alt) && textSearchApps().isEmpty()) {
                MapTarget r = searchAlt(q, alt);
                // Only a hit is confirmed; a miss falls through to the plain geo: link, which
                // may still work when the app query itself failed.
                if (r.failure == null) {
                    return confirmPlace(session, overDriveRoutingReady() ? "overdrive" : "telenav", r);
                }
            }
            return launchWithText(null, "the map app", placeFor(q, alt));
        });
    }

    // A named map that is not one of the known ones, or a known one that is not installed:
    // it is looked up among the map apps on the car, and a hit is used; no hit is a failure with
    // the ask message for the given reason.
    private static Result namedOther(String app, String q, String alt, String session, String missReason) {
        List<NavApp> apps = navApps();
        NavApp hit = findNavApp(app, apps);
        if (hit != null) {
            String pkg = hit.pkg;
            if (TELENAV.equals(pkg)) return viaTelenavResolved(q, alt, session);
            if (CAR_MAP.equals(pkg)) {
                return namedCoordinateMap("car", q, alt, session,
                        r -> viaCarMap(r),
                        "The car's map did not open.");
            }
            return launchWithText(pkg, hit.label, placeFor(q, alt));
        }
        return new Result(VoiceIntentExecutor.FAILED, askMessage(missReason, labels(apps)));
    }

    // The map app on the car that the driver's words name, or null.
    private static NavApp findNavApp(String app) {
        return findNavApp(app, navApps());
    }

    private static NavApp findNavApp(String app, List<NavApp> apps) {
        try {
            JSONArray list = new JSONArray();
            for (NavApp a : apps) list.put(new JSONObject().put("package", a.pkg).put("label", a.label));
            JSONObject hit = VoiceAppOpener.match(app, list);
            if (hit == null) return null;
            String pkg = hit.optString("package");
            for (NavApp a : apps) {
                if (a.pkg.equals(pkg)) return a;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // Telenav has no distance limit; the resolved place is sent to it, or the failure is named.
    private static Result viaTelenavResolved(String q, String alt, String session) {
        MapTarget r = resolveForMap(q, alt, false);
        if (r.failure != null) {
            // The driver's name was not found: the other name is searched once, and a hit is
            // confirmed before it is opened.
            if (triesSecondName(r.code, alt)) {
                MapTarget a = searchAlt(q, alt);
                if (a.failure != null) {
                    return new Result(VoiceIntentExecutor.FAILED, namedFailure(a.failure.message));
                }
                return confirmPlace(session, "telenav", a);
            }
            return new Result(VoiceIntentExecutor.FAILED, namedFailure(r.failure.message));
        }
        return viaTelenav(r.target);
    }

    // The resolved place handed to a coordinate-only map's opener.
    private interface MapOpener {
        Result open(MapTarget r);
    }

    // The named coordinate-only map (OverDrive's own map or the car's): the place is geocoded
    // with the distance limit, a far place or a hit under the other name is confirmed before it
    // is opened, and a launch failure is the given message.
    private static Result namedCoordinateMap(String map, String q, String alt, String session,
            MapOpener opener, String openFailed) {
        MapTarget r = resolveForMap(q, alt, true);
        if (r.failure != null) {
            // The driver named the map, so a far place is confirmed, not refused.
            if ("too_far".equals(r.code)) return confirmPlace(session, map, r);
            // The driver's name was not found: the other name is searched once, and a hit is
            // confirmed before it is opened.
            if (triesSecondName(r.code, alt)) {
                MapTarget a = searchAlt(q, alt);
                if (a.failure != null) return new Result(VoiceIntentExecutor.FAILED,
                        namedFailure(a.failure.message));
                return confirmPlace(session, map, a);
            }
            return new Result(VoiceIntentExecutor.FAILED, namedFailure(r.failure.message));
        }
        Result opened = opener.open(r);
        if (VoiceIntentExecutor.DONE.equals(opened.code)) return opened;
        return new Result(VoiceIntentExecutor.FAILED, openFailed);
    }

    // A named known map (google, waze, telenav, overdrive or car); it never falls back to
    // another app by itself. When the named app is not installed, the driver's words are looked
    // up among the map apps on the car (a listed label can read as a known choice).
    private static Result namedKnown(String choice, String app, String q, String alt, String session) {
        if ("google".equals(choice)) {
            if (installed(GOOGLE_MAPS)) {
                return launchWithText(GOOGLE_MAPS, "Google Maps", placeFor(q, alt));
            }
            return namedOther(app, q, alt, session, "Google Maps is not on the car.");
        }
        if ("waze".equals(choice)) {
            if (installed(WAZE)) {
                return launchWithText(WAZE, "Waze", placeFor(q, alt));
            }
            return namedOther(app, q, alt, session, "Waze is not on the car.");
        }
        if ("telenav".equals(choice)) {
            if (installed(TELENAV)) return viaTelenavResolved(q, alt, session);
            return namedOther(app, q, alt, session, "Telenav is not on the car.");
        }
        if ("car".equals(choice)) {
            if (!installed(CAR_MAP)) {
                return namedOther(app, q, alt, session, "The car's own map is not on the car.");
            }
            return namedCoordinateMap("car", q, alt, session,
                    r -> viaCarMap(r),
                    "The car's map did not open.");
        }
        // overdrive
        if (!overDriveRoutingReady()) {
            return new Result(VoiceIntentExecutor.FAILED,
                    "OverDrive's own map needs a routing key in its settings.");
        }
        return namedCoordinateMap("overdrive", q, alt, session,
                r -> viaOverDriveMap(r),
                "OverDrive's map did not open.");
    }

    // When another map app is used instead of the preferred one, the message carries the
    // reason and tells the assistant to say it in a few words.
    static String insteadMessage(String reason, String label, String message) {
        return reason + " So " + label + " is used instead. Tell the driver that in a few words. "
                + message;
    }

    private static List<String> labels(List<NavApp> apps) {
        List<String> out = new ArrayList<String>();
        for (NavApp a : apps) out.add(a.label);
        return out;
    }

    // The one launch path for Google Maps, Waze, any other text-search map app and the plain
    // geo: link (pkg null): the original text is sent as is (the app has its own search).
    private static Result launchWithText(String pkg, String label, Place place) {
        if (pkg != null && !SAFE_PACKAGE.matcher(pkg).matches()) {
            return new Result(VoiceIntentExecutor.FAILED, "That map app cannot be used for navigation by voice.");
        }
        String uri = uriFor(pkg, place);
        String cmd = "am start -a android.intent.action.VIEW -f 0x10000000 -d '" + uri + "'"
                + (pkg == null ? "" : " -p " + pkg);
        String output = runShell(cmd);
        // am exits 0 even when nothing resolves the intent; its output says so.
        boolean ok = output != null && !output.contains("Error");
        logger.info("Voice navigation via " + (pkg == null ? "geo:" : pkg) + ": ok=" + ok);
        if (!ok) {
            return pkg == null
                    ? new Result(VoiceIntentExecutor.FAILED, "No navigation app is installed.")
                    : new Result(VoiceIntentExecutor.FAILED, label + " did not start.");
        }
        return new Result(VoiceIntentExecutor.DONE, sentMessage(label, place));
    }

    /** A saved place by name ("home", "Work", …) under either the query or its other name, else null. */
    private static Place savedPlace(String query, String alt) {
        try {
            List<com.overdrive.app.surveillance.SafeLocation> zones =
                    com.overdrive.app.surveillance.SafeLocationManager.getInstance().getZones();
            Place byAlt = null;
            for (com.overdrive.app.surveillance.SafeLocation zone : zones) {
                String name = zone.getName();
                if (name == null) continue;
                String trimmed = name.trim();
                if (trimmed.equalsIgnoreCase(query)) {
                    return new Place(trimmed, zone.getLatitude(), zone.getLongitude());
                }
                if (byAlt == null && !alt.isEmpty() && trimmed.equalsIgnoreCase(alt)) {
                    byAlt = new Place(trimmed, zone.getLatitude(), zone.getLongitude());
                }
            }
            return byAlt;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // The place an app is given: the saved place with its coordinates when there is one, else
    // the query text without coordinates.
    private static Place placeFor(String q, String alt) {
        return placeOrText(savedPlace(q, alt), q);
    }

    /** Telenav routes only to coordinates, so the resolved place is sent as is. */
    private static Result viaTelenav(Place target) {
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

    // Resolves coordinates (geocoding when needed) and refuses a far, non-saved match;
    // failure is set when navigation cannot continue, else target and km are filled in. code
    // says which way the place was found (saved, found or alt) or which failure happened
    // (not_found, too_far or search_failed).
    static final class MapTarget {
        final Result failure;
        final Place target;
        final double km;
        final String code;

        MapTarget(Result failure, Place target, double km, String code) {
            this.failure = failure;
            this.target = target;
            this.km = km;
            this.code = code;
        }
    }

    // A far geocode hit is refused only when the map enforces the distance limit.
    static boolean refuseAsTooFar(boolean limit, double km) {
        return limit && tooFarForOwnMap(km);
    }

    // How a geocoded hit is treated: a hit beyond the match limit is not a match at all, so it
    // is not found; a far one is too far only for a map that enforces the limit.
    static String hitCode(double km, boolean limit) {
        if (beyondMatch(km)) return "not_found";
        return refuseAsTooFar(limit, km) ? "too_far" : "found";
    }

    // The place for a query: a saved place by name wins with no distance limit, else the
    // geocoded place. The distance limit applies only when limit is true (OverDrive's own map);
    // Telenav has no distance limit.
    private static MapTarget resolveForMap(String q, String alt, boolean limit) {
        Place saved = savedPlace(q, alt);
        MapTarget r;
        if (saved != null) {
            double[] fix = currentFix(); // NaN when there is no fix, so km is NaN too
            r = new MapTarget(null, saved,
                    distanceKm(fix[0], fix[1], saved.lat, saved.lng), "saved");
        } else {
            Place target = geocode(q);
            if (target == null || !target.hasCoordinates()) {
                // A transport failure is a dead network, not a missing place.
                com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError err =
                        com.overdrive.app.navmap.nav.ForwardGeocoder.INSTANCE.getLastError();
                if (err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.TIMEOUT
                        || err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.NETWORK) {
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            "The map search could not be reached."), null, Double.NaN, "search_failed");
                } else {
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            notFoundReason(q)), null, Double.NaN, "not_found");
                }
            } else {
                double[] fix = currentFix(); // NaN when there is no fix, so km is NaN too
                double km = distanceKm(fix[0], fix[1], target.lat, target.lng);
                String code = hitCode(km, limit);
                if ("not_found".equals(code)) {
                    // A hit on another continent is not the place the driver named; the other
                    // name is tried as for any not-found place.
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            notFoundReason(q)), null, Double.NaN, code);
                } else if ("too_far".equals(code)) {
                    // The place is remembered under a confirm token, so a clear yes opens it.
                    r = new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                            tooFarReason(target, km)), target, km, code);
                } else {
                    r = new MapTarget(null, target, km, code);
                }
            }
        }
        logger.info("Voice navigation place: " + r.code); // never the place
        return r;
    }

    // The other name searched once: a hit is code "alt" (it is confirmed, never opened at once),
    // a miss is the same not-found failure as the driver's name.
    private static MapTarget searchAlt(String q, String alt) {
        Place target = geocode(alt);
        if (target == null || !target.hasCoordinates()) {
            com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError err =
                    com.overdrive.app.navmap.nav.ForwardGeocoder.INSTANCE.getLastError();
            if (err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.TIMEOUT
                    || err == com.overdrive.app.navmap.nav.ForwardGeocoder.SearchError.NETWORK) {
                return new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                        "The map search could not be reached."), null, Double.NaN, "search_failed");
            }
            return new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                    notFoundReason(q)), null, Double.NaN, "not_found");
        }
        double[] fix = currentFix(); // NaN when there is no fix, so km is NaN too
        double km = distanceKm(fix[0], fix[1], target.lat, target.lng);
        if (beyondMatch(km)) {
            logger.info("Voice navigation place: not_found"); // never the place
            return new MapTarget(new Result(VoiceIntentExecutor.FAILED,
                    notFoundReason(q)), null, Double.NaN, "not_found");
        }
        logger.info("Voice navigation place: alt"); // never the place
        return new MapTarget(null, target, km, "alt");
    }

    // Routing is set up when Google routing is active or a Valhalla key is configured.
    private static boolean overDriveRoutingReady() {
        try {
            return com.overdrive.app.navmap.nav.NavRouting.googleActive()
                    || com.overdrive.app.navmap.NavMapConfig.fromUnifiedConfig().isRoutingConfigured();
        } catch (Throwable t) {
            return false;
        }
    }

    // OverDrive's own map opens a route from the resolved coordinates and starts it by itself.
    private static Result viaOverDriveMap(MapTarget r) {
        Place target = r.target;
        String output = runShell(overDriveMapCommand(target));
        boolean ok = overDriveMapStarted(output);
        logger.info("Voice navigation via OverDrive map: ok=" + ok); // never the place
        if (!ok) {
            return new Result(VoiceIntentExecutor.FAILED, "OverDrive's map did not open.");
        }
        return new Result(VoiceIntentExecutor.DONE, overDriveMapMessage(target, r.km));
    }

    // The car's built-in map opens a route from the resolved coordinates and starts it by itself.
    private static Result viaCarMap(MapTarget r) {
        Place target = r.target;
        String output = runShell(carMapCommand(target));
        // am exits 0 even when nothing resolves the intent; its output says so.
        boolean ok = output != null && !output.contains("Error");
        logger.info("Voice navigation via the car's map: ok=" + ok); // never the place
        if (!ok) {
            return new Result(VoiceIntentExecutor.FAILED, "The car's map did not open.");
        }
        return new Result(VoiceIntentExecutor.DONE, carMapMessage(target, r.km));
    }

    // The success message tells the driver the place name and distance so a wrong place is noticed.
    static String overDriveMapMessage(Place target, double km) {
        return "OverDrive's own map was opened with the route to " + target.label
                + (Double.isNaN(km) ? "" : ", about " + Math.round(km) + " km away")
                + ". It works out the route and starts by itself. Say it is being set up, not "
                + "that guidance has started.";
    }

    // The am command for the car's built-in map: it starts a route from the coordinates of the
    // geo: link only, never from text, so the place must be resolved first.
    static String carMapCommand(Place target) {
        return "am start -a android.intent.action.VIEW -f 0x10000000 -n "
                + CAR_MAP + "/" + CAR_MAP_ACTIVITY + " -d '" + uriFor(CAR_MAP, target) + "'";
    }

    // The success message tells the driver the place name and distance so a wrong place is
    // noticed; the distance is left out when it is unknown (no fix).
    static String carMapMessage(Place target, double km) {
        return "The car's map was opened with the route to " + target.label
                + (Double.isNaN(km) ? "" : ", about " + Math.round(km) + " km away")
                + ". It works out the route and starts by itself. Say it is being set up, not "
                + "that guidance has started.";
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
