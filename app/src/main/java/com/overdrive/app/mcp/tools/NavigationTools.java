package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.navmap.nav.ForwardGeocoder;
import com.overdrive.app.navmap.nav.NavApps;
import com.overdrive.app.navmap.nav.SearchResult;
import com.overdrive.app.server.HttpServer;
import com.overdrive.app.telenav.DeferredNavEntry;
import com.overdrive.app.telenav.DeferredNavManager;
import com.overdrive.app.telenav.SavedPlaceLookup;
import com.overdrive.app.telenav.TelenavActions;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Destinations for the car. {@code set_destination} queues one: the car shows a one-tap card with
 * the real place and its distance, and only the driver's Accept opens it in their navigation app.
 * {@code cancel_destination} drops it. Both need a control token and "Allow vehicle control".
 * Labels and addresses come from the agent: they are cleaned, length-capped and only ever shown or
 * searched as plain text.
 */
public final class NavigationTools {

    static final int MAX_ADDRESS = 200;
    /** A saved place's name as list_saved_places gives it ({@link ReadFormat#placeName}). */
    static final int MAX_PLACE_NAME = ReadFormat.PLACE_NAME_MAX;
    /** A label longer than this is refused unread; a shorter one is cleaned and capped at 60. */
    static final int MAX_RAW_LABEL = 1000;
    /** Address hits this close to each other are the same place. */
    static final double SAME_PLACE_KM = 1.0;
    /** A best address match farther than this from the car is checked with the user first. */
    static final double FAR_KM = 50.0;
    /** A saved place this close names a sent point when the map search can't. */
    static final double NEAR_SAVED_KM = 0.2;
    static final int MAX_CANDIDATES = 3;
    static final int MAX_PLACE_NAMES = 20;
    static final int SEARCH_LIMIT = 5;
    static final long GEOCODE_TIMEOUT_MS = 10_000L;
    static final long REVERSE_TIMEOUT_MS = 5_000L;

    static final String FROM_COORDINATES = "coordinates";
    static final String FROM_ADDRESS = "address";
    static final String FROM_PLACE = "place";

    static final String SET_DESCRIPTION = "Queue a navigation destination. Send exactly one of lat+lon, address "
            + "or place: {lat, lon, label} preferred; "
            + "{address, label} or a saved place name (Home/Work) also work — ambiguous or far matches "
            + "return candidates and 'send coordinates' instead of guessing. NEVER starts navigation: the "
            + "car shows a one-tap card with the real address and distance, and the driver confirms every "
            + "time. Car off: queued, the card shows at the next start. Car moving: queued silently, shown "
            + "when the car is next in Park or started. Only one destination waits; a new one replaces it; "
            + "queued destinations expire after 12 h. Send only coordinates/address and a short label — "
            + "never calendar or email details. Use for 'take me to my next meeting' (read the calendar "
            + "yourself, send only the destination) and flight/hotel emails.";
    static final String CANCEL_DESCRIPTION = "Drop the queued destination, if any.";

    static final String AMBIGUOUS_MESSAGE = "Several places match that address. Ask the user which one "
            + "they mean, then call set_destination again with its lat and lon.";

    static final Set<String> SET_KEYS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("lat", "lon", "address", "place", "label")));
    static final Set<String> NO_KEYS = Collections.emptySet();

    // Map searches bounded by a timeout; two at a time (the control rate limit keeps it rare).
    private static final ThreadPoolExecutor LOOKUPS = new ThreadPoolExecutor(
            0, 2, 30L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), r -> {
                Thread t = new Thread(r, "mcp-nav-lookup");
                t.setDaemon(true);
                return t;
            });

    private NavigationTools() {}

    public static List<McpTool> all() {
        List<McpTool> out = new ArrayList<McpTool>();
        out.add(new SetDestination());
        out.add(new CancelDestination());
        return Collections.unmodifiableList(out);
    }

    static final class SetDestination implements McpTool {
        @Override
        public String name() {
            return "set_destination";
        }

        @Override
        public String title() {
            return "Set destination";
        }

        @Override
        public String description() {
            return SET_DESCRIPTION;
        }

        @Override
        public JSONObject inputSchema() {
            JSONObject schema = McpSchema.object()
                    .number("lat", "Latitude in decimal degrees (WGS84), with lon. Preferred.", -90, 90)
                    .number("lon", "Longitude in decimal degrees (WGS84), with lat.", -180, 180)
                    .string("address", "A street address or place name on one line, when you have no "
                            + "coordinates.", MAX_ADDRESS)
                    .string("place", "The name of one of the owner's saved places (list_saved_places), "
                            + "for example Home or Work.", MAX_PLACE_NAME)
                    .string("label", "A short plain-text label for the card, for example Dentist. Never "
                            + "calendar or email details.", DeferredNavEntry.MAX_LABEL)
                    .build();
            // lat and lon only together; something must be sent (exactly one way is checked on the car).
            JSONObject pairs = new JSONObject();
            put(pairs, "lat", new JSONArray().put("lon"));
            put(pairs, "lon", new JSONArray().put("lat"));
            put(schema, "dependentRequired", pairs);
            put(schema, "minProperties", 1);
            return schema;
        }

        @Override
        public McpScope scope() {
            return McpScope.CONTROL;
        }

        @Override
        public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            McpToolResult refused = gate(ctx);
            if (refused != null) return refused;
            Request r = parse(args);
            Object found = FROM_COORDINATES.equals(r.from) ? resolvePoint(r)
                    : FROM_ADDRESS.equals(r.from) ? resolveAddress(r) : resolvePlace(r);
            if (found instanceof McpToolResult) return (McpToolResult) found;
            Resolved d = (Resolved) found;
            DeferredNavEntry.Offer offer = DeferredNavManager.offerMuse(r.label, d.cardPlace, d.lat, d.lng);
            if (offer == null) {
                return McpToolResult.error(McpErrors.FAILED,
                        "The car could not save the destination. Try again in a minute.");
            }
            JSONObject out = new JSONObject();
            out.put("status", offer.shown ? "shown" : "queued");
            out.put("label", r.label.isEmpty() ? d.agentPlace : r.label);
            out.put("resolvedFrom", r.from);
            out.put("app", offer.app);
            out.put("place", d.agentPlace);
            return McpToolResult.ok(out).audit(auditLabel(r.label, d.auditName));
        }
    }

    static final class CancelDestination implements McpTool {
        @Override
        public String name() {
            return "cancel_destination";
        }

        @Override
        public String title() {
            return "Cancel destination";
        }

        @Override
        public String description() {
            return CANCEL_DESCRIPTION;
        }

        @Override
        public JSONObject inputSchema() {
            return McpSchema.empty();
        }

        @Override
        public McpScope scope() {
            return McpScope.CONTROL;
        }

        @Override
        public boolean idempotent() {
            return true;
        }

        @Override
        public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            McpToolResult refused = gate(ctx);
            if (refused != null) return refused;
            McpArgs.onlyKeys(args, NO_KEYS);
            DeferredNavEntry dropped;
            try {
                dropped = DeferredNavManager.cancelMuse();
            } catch (IllegalStateException notWritten) {
                return McpToolResult.error(McpErrors.FAILED,
                        "The car could not drop the destination. Try again in a minute.");
            }
            JSONObject out = new JSONObject();
            out.put("cancelled", dropped != null);
            if (dropped != null && !dropped.label.isEmpty()) out.put("label", dropped.label);
            return McpToolResult.ok(out)
                    .audit(dropped == null ? "nothing queued" : auditLabel(dropped.label, ""));
        }
    }

    // ---- Gates (request thread) ----

    /** Null when this request may queue a destination; otherwise the refusal. */
    static McpToolResult gate(McpCallContext ctx) {
        if (HttpServer.callerFacts() == null) {
            return McpToolResult.error(McpErrors.INTERNAL,
                    "Destinations are taken only from an agent request to the car.");
        }
        if (ctx == null || ctx.tokenScope != McpScope.CONTROL) {
            return McpToolResult.error(McpErrors.SCOPE_DENIED,
                    "This token can only read the car. Sending a destination needs a control token.");
        }
        if (!ctx.controlAllowed()) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED,
                    "'Allow vehicle control' is off in the car's Muse settings, so no destination can be "
                            + "sent. Ask the owner to switch it on in the car.");
        }
        return null;
    }

    // ---- Arguments (pure) ----

    /** A validated set_destination request. */
    static final class Request {
        final String from;
        final double lat;
        final double lon;
        final String address;
        final String place;
        /** Cleaned plain text; "" when none. */
        final String label;

        Request(String from, double lat, double lon, String address, String place, String label) {
            this.from = from;
            this.lat = lat;
            this.lon = lon;
            this.address = address;
            this.place = place;
            this.label = label;
        }
    }

    /** Exactly one of lat+lon, address or place, and an optional label. */
    static Request parse(JSONObject args) throws McpArgs.Invalid {
        JSONObject a = args == null ? new JSONObject() : args;
        McpArgs.onlyKeys(a, SET_KEYS);
        boolean hasLat = present(a, "lat");
        boolean hasLon = present(a, "lon");
        if (hasLat != hasLon) throw new McpArgs.Invalid("Send 'lat' and 'lon' together");
        String address = McpArgs.str(a, "address", MAX_ADDRESS, false);
        String place = McpArgs.str(a, "place", MAX_PLACE_NAME, false);
        int given = (hasLat ? 1 : 0) + (address != null ? 1 : 0) + (place != null ? 1 : 0);
        if (given == 0) throw new McpArgs.Invalid("Send one of: 'lat' and 'lon', 'address', or 'place'");
        if (given > 1) throw new McpArgs.Invalid("Send only one of: 'lat' and 'lon', 'address', or 'place'");
        String label = label(a);
        if (hasLat) {
            double lat = McpArgs.numIn(a, "lat", -90, 90, true, Double.NaN);
            double lon = McpArgs.numIn(a, "lon", -180, 180, true, Double.NaN);
            try {
                TelenavActions.validateCoordinates(lat, lon);
            } catch (IllegalArgumentException invalid) {
                throw new McpArgs.Invalid("'lat' and 'lon' are not a valid point");
            }
            if (lat == 0.0 && lon == 0.0) throw new McpArgs.Invalid("'lat' 0, 'lon' 0 is not a destination");
            return new Request(FROM_COORDINATES, lat, lon, null, null, label);
        }
        if (address != null) {
            if (looksLikeLink(address)) {
                throw new McpArgs.Invalid("'address' must be a street address or place name, not a link. "
                        + "For a map link, send its lat and lon.");
            }
            return new Request(FROM_ADDRESS, Double.NaN, Double.NaN, address, null, label);
        }
        return new Request(FROM_PLACE, Double.NaN, Double.NaN, null, place, label);
    }

    private static boolean present(JSONObject a, String key) {
        return a.has(key) && !a.isNull(key);
    }

    /** The label as plain text: control characters stripped, invisible ones dropped, capped at 60. */
    static String label(JSONObject a) throws McpArgs.Invalid {
        Object v = a.opt("label");
        if (v == null || v == JSONObject.NULL) return "";
        if (!(v instanceof String)) throw new McpArgs.Invalid("'label' must be a string");
        String raw = (String) v;
        if (raw.length() > MAX_RAW_LABEL) {
            throw new McpArgs.Invalid("'label' is longer than " + DeferredNavEntry.MAX_LABEL + " characters");
        }
        return DeferredNavEntry.cleanText(raw, DeferredNavEntry.MAX_LABEL);
    }

    // A link would send the car's map search to fetch it.
    static boolean looksLikeLink(String address) {
        String l = address.toLowerCase(Locale.ROOT);
        return l.contains("://") || l.startsWith("www.") || l.contains("goo.gl") || l.contains("maps.app");
    }

    // ---- Address matches (pure) ----

    /** A map search hit and its straight-line distance from the car (NaN without a fix). */
    static final class Hit {
        final String label;
        final double lat;
        final double lng;
        final double km;

        Hit(String label, double lat, double lng, double km) {
            this.label = label;
            this.lat = lat;
            this.lng = lng;
            this.km = km;
        }
    }

    /** One hit from a search result: its name, with the qualifier after it, cleaned. */
    static Hit hit(String label, String secondary, double lat, double lng, double fixLat, double fixLng) {
        String l = label == null ? "" : label.trim();
        if (secondary != null && !secondary.trim().isEmpty()) l = l + ", " + secondary.trim();
        return new Hit(DeferredNavEntry.cleanText(l, DeferredNavEntry.MAX_PLACE), lat, lng,
                NavApps.distanceKm(fixLat, fixLng, lat, lng));
    }

    /** What an address search found: one place to use, or candidates to ask about. */
    static final class Verdict {
        /** The place to use; null when the user must choose. */
        final Hit chosen;
        /** Best first, at most 3, when {@link #chosen} is null. */
        final List<Hit> candidates;
        /** The best match is far from the car. */
        final boolean far;

        Verdict(Hit chosen, List<Hit> candidates, boolean far) {
            this.chosen = chosen;
            this.candidates = candidates;
            this.far = far;
        }
    }

    /**
     * Null when nothing usable matched. The best hit is used when no other distinct place (more
     * than 1 km from it) is near the car, or any other when the car has no fix; a best hit more than
     * 50 km away is never used as is. Otherwise the distinct places, best first, are candidates.
     */
    static Verdict classify(List<Hit> hits) {
        List<Hit> places = new ArrayList<Hit>();
        if (hits != null) {
            for (Hit h : hits) {
                if (h == null || h.label.isEmpty() || !DeferredNavEntry.validPoint(h.lat, h.lng)
                        || (h.lat == 0.0 && h.lng == 0.0)) continue;
                boolean same = false;
                for (Hit p : places) {
                    if (NavApps.distanceKm(p.lat, p.lng, h.lat, h.lng) <= SAME_PLACE_KM) {
                        same = true;
                        break;
                    }
                }
                if (!same) places.add(h);
            }
        }
        if (places.isEmpty()) return null;
        Hit best = places.get(0);
        boolean far = !Double.isNaN(best.km) && best.km > FAR_KM;
        List<Hit> candidates = new ArrayList<Hit>();
        candidates.add(best);
        for (int i = 1; i < places.size() && candidates.size() < MAX_CANDIDATES; i++) {
            Hit h = places.get(i);
            if (far || Double.isNaN(h.km) || h.km <= FAR_KM) candidates.add(h);
        }
        if (!far && candidates.size() == 1) return new Verdict(best, Collections.<Hit>emptyList(), false);
        return new Verdict(null, candidates, far);
    }

    /** Candidates as the agent gets them: {label, lat, lon, distanceKm (null without a fix)}. */
    static JSONArray candidatesJson(List<Hit> hits) {
        JSONArray out = new JSONArray();
        for (Hit h : hits) {
            if (out.length() >= MAX_CANDIDATES) break;
            JSONObject o = new JSONObject();
            put(o, "label", h.label);
            put(o, "lat", round(h.lat, 6));
            put(o, "lon", round(h.lng, 6));
            put(o, "distanceKm", Double.isNaN(h.km) ? JSONObject.NULL : (Object) round(h.km, 1));
            out.put(o);
        }
        return out;
    }

    static String farMessage(double km) {
        return "The best match is about " + Math.round(km) + " km from the car. If that is the place, call "
                + "set_destination again with its lat and lon; if not, ask the user for a fuller address.";
    }

    static double round(double v, int decimals) {
        double f = Math.pow(10, decimals);
        return Math.round(v * f) / f;
    }

    // ---- Saved places (pure) ----

    /**
     * The index of the saved place called {@code query}, or -1. Both sides are read as
     * list_saved_places lists them ({@link ReadFormat#placeName}), then compared ignoring case, so a
     * listed name sent back always matches.
     */
    static int findPlace(List<String> names, String query) {
        String q = normalName(query);
        if (q.isEmpty() || names == null) return -1;
        for (int i = 0; i < names.size(); i++) {
            if (q.equals(normalName(names.get(i)))) return i;
        }
        return -1;
    }

    static String normalName(String s) {
        String n = ReadFormat.placeName(s);
        return n == null ? "" : n.toLowerCase(Locale.ROOT);
    }

    /** The saved names for a not_found reply, as list_saved_places lists them: each once, at most 20. */
    static JSONArray namesJson(List<String> names) {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<String>();
        for (String n : names) {
            if (out.length() >= MAX_PLACE_NAMES) break;
            String listed = ReadFormat.placeName(n);
            if (listed != null && seen.add(listed.toLowerCase(Locale.ROOT))) out.put(listed);
        }
        return out;
    }

    /** The name of the closest saved place within {@code maxKm} of the point, or null. */
    static String nearestName(List<String> names, List<double[]> points, double lat, double lng, double maxKm) {
        String best = null;
        double bestKm = Double.MAX_VALUE;
        for (int i = 0; i < names.size() && i < points.size(); i++) {
            double[] p = points.get(i);
            double km = NavApps.distanceKm(lat, lng, p[0], p[1]);
            if (!Double.isNaN(km) && km <= maxKm && km < bestKm) {
                bestKm = km;
                best = names.get(i);
            }
        }
        return best;
    }

    /** The activity-log line: the label, else the saved place's name, else "Destination"; never coordinates. */
    static String auditLabel(String label, String savedName) {
        if (label != null && !label.isEmpty()) return label;
        if (savedName != null && !savedName.isEmpty()) return savedName;
        return "Destination";
    }

    // ---- Resolving (daemon) ----

    /** A destination with its point and its place as the card, the agent and the activity log see it. */
    static final class Resolved {
        final double lat;
        final double lng;
        final String cardPlace;
        /** Never a saved place's name found from the point: a saved place's location stays on the car. */
        final String agentPlace;
        /** A saved place's name when one was sent by name; else "". */
        final String auditName;

        Resolved(double lat, double lng, String cardPlace, String agentPlace, String auditName) {
            this.lat = lat;
            this.lng = lng;
            this.cardPlace = cardPlace;
            this.agentPlace = agentPlace;
            this.auditName = auditName;
        }
    }

    /** lat/lon: named by the reverse geocoder, else by a saved place a few metres away (card only), else the point. */
    static Object resolvePoint(Request r) {
        String coords = DeferredNavEntry.coordsLine(r.lat, r.lon);
        String reversed = bounded(() -> {
            SearchResult hit = ForwardGeocoder.INSTANCE.reverse(r.lat, r.lon);
            return hit == null ? null : hit.getLabel();
        }, REVERSE_TIMEOUT_MS);
        String named = DeferredNavEntry.cleanText(reversed, DeferredNavEntry.MAX_PLACE);
        if (!named.isEmpty()) return new Resolved(r.lat, r.lon, named, named, "");
        List<SavedPlaceLookup.Place> saved = savedPlaces();
        List<String> names = new ArrayList<String>();
        List<double[]> points = new ArrayList<double[]>();
        for (SavedPlaceLookup.Place p : saved) {
            names.add(p.name);
            points.add(new double[] {p.lat, p.lng});
        }
        String near = nearestName(names, points, r.lat, r.lon, NEAR_SAVED_KM);
        if (near != null) return new Resolved(r.lat, r.lon, near, coords, "");
        return new Resolved(r.lat, r.lon, coords, coords, "");
    }

    static Object resolveAddress(Request r) throws JSONException {
        double[] fix = carFix();
        Search s = bounded(() -> search(r.address, fix[0], fix[1]), GEOCODE_TIMEOUT_MS);
        if (s == null) {
            return McpToolResult.error(McpErrors.FAILED,
                    "The car's map search did not answer in time. Try again, or send lat and lon.");
        }
        Verdict v = classify(s.hits);
        if (v == null) {
            if (s.transportFailed) {
                return McpToolResult.error(McpErrors.FAILED,
                        "The car could not reach its map search. Try again, or send lat and lon.");
            }
            return McpToolResult.error(McpErrors.NOT_FOUND, "No place matches that address. Ask the user for "
                    + "a fuller address (street and town), or send lat and lon.");
        }
        if (v.chosen == null) {
            JSONObject details = new JSONObject()
                    .put("reason", v.far ? "far" : "ambiguous")
                    .put("candidates", candidatesJson(v.candidates));
            return McpToolResult.error(McpErrors.INVALID_ARGUMENT,
                    v.far ? farMessage(v.candidates.get(0).km) : AMBIGUOUS_MESSAGE, details);
        }
        Hit h = v.chosen;
        return new Resolved(h.lat, h.lng, h.label, h.label, "");
    }

    static Object resolvePlace(Request r) throws JSONException {
        List<SavedPlaceLookup.Place> saved = savedPlaces();
        List<String> names = new ArrayList<String>();
        for (SavedPlaceLookup.Place p : saved) names.add(p.name);
        int i = findPlace(names, r.place);
        if (i < 0) {
            return McpToolResult.error(McpErrors.NOT_FOUND, "No saved place has that name. Use a name from "
                    + "list_saved_places, or send lat and lon.", new JSONObject().put("places", namesJson(names)));
        }
        SavedPlaceLookup.Place p = saved.get(i);
        String name = ReadFormat.placeName(p.name);
        return new Resolved(p.lat, p.lng, name, name, name);
    }

    /** What one map search returned. */
    static final class Search {
        final List<Hit> hits;
        /** The search could not be reached (timeout, no network). */
        final boolean transportFailed;

        Search(List<Hit> hits, boolean transportFailed) {
            this.hits = hits;
            this.transportFailed = transportFailed;
        }
    }

    // ForwardGeocoder keeps one last error for the whole process: a search here and the read of its
    // error stay together (a voice search at the same moment can still overwrite it).
    private static final Object SEARCH_LOCK = new Object();

    private static Search search(String address, double fixLat, double fixLng) {
        List<SearchResult> raw;
        ForwardGeocoder.SearchError err;
        synchronized (SEARCH_LOCK) {
            raw = ForwardGeocoder.INSTANCE.search(address, SEARCH_LIMIT,
                    Double.isNaN(fixLat) ? null : fixLat, Double.isNaN(fixLng) ? null : fixLng);
            err = ForwardGeocoder.INSTANCE.getLastError();
        }
        List<Hit> hits = new ArrayList<Hit>();
        if (raw != null) {
            for (SearchResult x : raw) {
                if (x != null) hits.add(hit(x.getLabel(), x.getSecondary(), x.getLat(), x.getLng(), fixLat, fixLng));
            }
        }
        return new Search(hits, err == ForwardGeocoder.SearchError.TIMEOUT
                || err == ForwardGeocoder.SearchError.NETWORK);
    }

    private static List<SavedPlaceLookup.Place> savedPlaces() {
        try {
            return SavedPlaceLookup.all();
        } catch (Throwable t) {
            return Collections.emptyList();
        }
    }

    // The car's GPS fix as {lat, lng}; NaN without one.
    private static double[] carFix() {
        try {
            com.overdrive.app.monitor.GpsMonitor.GpsFixSnapshot f =
                    com.overdrive.app.monitor.GpsMonitor.getInstance().getFixSnapshot();
            if (f != null && f.hasLocation()) return new double[] {f.latitude, f.longitude};
        } catch (Throwable ignored) {
        }
        return new double[] {Double.NaN, Double.NaN};
    }

    /** {@code task} on a lookup thread for at most {@code timeoutMs}; null on timeout, failure, or both threads busy. */
    private static <T> T bounded(Callable<T> task, long timeoutMs) {
        Future<T> f;
        try {
            f = LOOKUPS.submit(task);
        } catch (RejectedExecutionException busy) {
            return null;
        }
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            f.cancel(true);
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            return null;
        } catch (ExecutionException failed) {
            return null;
        }
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
