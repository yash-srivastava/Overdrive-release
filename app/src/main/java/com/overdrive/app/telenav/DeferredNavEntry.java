package com.overdrive.app.telenav;

import com.overdrive.app.navmap.nav.NavApps;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The one destination waiting for the driver, as the {@code deferred_nav} config section stores it:
 * a phone "navigate here" that came while the car was off, or a destination Muse sent. A new one
 * replaces the old one. The queue rules, the text cleaning and the card request are here so they
 * run on the JVM in tests. Pure JVM.
 */
public final class DeferredNavEntry {

    public static final String SOURCE_PHONE = "phone";
    public static final String SOURCE_MUSE = "muse";
    /** A Muse destination waits 12 h; a phone one as long as the deferred-nav expiry setting says. */
    public static final long MUSE_TTL_MS = 12L * 3_600_000L;
    public static final int MAX_LABEL = 60;
    public static final int MAX_PLACE = 160;
    /** Shows of one Muse destination; it is put back after a drive-off only below this. */
    public static final int MAX_OFFERS = 3;
    /** Card apps sent to the app process, at most. */
    static final int MAX_APPS = 5;
    static final String DEFAULT_NAME = "Shared location";

    // What to do with a Muse destination now.
    public static final int SHOW_NOW = 0;
    public static final int QUEUE_FOR_START = 1;
    public static final int QUEUE_FOR_PARK = 2;

    // The gear as the daemon knows it.
    public static final int PARKED = 0;
    public static final int MOVING = 1;
    public static final int GEAR_UNKNOWN = 2;
    /** Faster than this is moving, whatever the gear reads. */
    public static final double MOVING_KMH = 3.0;
    /** Park held this long before a waiting Muse card shows. */
    public static final long PARK_SETTLE_MS = 3_000L;

    /** Random id ("" for a target stored before ids existed). */
    public final String id;
    public final String source;
    /** What the navigation app is given as the place's name. */
    public final String name;
    /** Muse: the agent's label, plain text ("" when none). */
    public final String label;
    /** Muse: the real place (address, saved place name or coordinates). */
    public final String place;
    public final double lat;
    public final double lng;
    public final long receivedAt;
    public final int offers;

    private DeferredNavEntry(String id, String source, String name, String label, String place,
                             double lat, double lng, long receivedAt, int offers) {
        this.id = id == null ? "" : id;
        this.source = source;
        this.name = name == null ? "" : name;
        this.label = label == null ? "" : label;
        this.place = place == null ? "" : place;
        this.lat = lat;
        this.lng = lng;
        this.receivedAt = receivedAt;
        this.offers = offers;
    }

    /** A phone "navigate here" target; {@code name} is kept as sent, like before. */
    public static DeferredNavEntry phone(String id, String name, double lat, double lng, long nowMs) {
        return new DeferredNavEntry(id, SOURCE_PHONE, name == null ? "" : name, "", "", lat, lng, nowMs, 0);
    }

    /** A Muse destination; label and place are cleaned and capped here. */
    public static DeferredNavEntry muse(String id, String label, String place, double lat, double lng,
                                        long nowMs) {
        String l = cleanText(label, MAX_LABEL);
        String p = cleanText(place, MAX_PLACE);
        if (p.isEmpty()) p = coordsLine(lat, lng);
        return new DeferredNavEntry(id, SOURCE_MUSE, l.isEmpty() ? p : l, l, p, lat, lng, nowMs, 0);
    }

    public DeferredNavEntry withOffers(int n) {
        return new DeferredNavEntry(id, source, name, label, place, lat, lng, receivedAt, n);
    }

    /** Put back after a drive-off: one more show counted, under a new id (the shown one is spent). */
    public DeferredNavEntry again(String newId) {
        return new DeferredNavEntry(newId, source, name, label, place, lat, lng, receivedAt, offers + 1);
    }

    public boolean isMuse() {
        return SOURCE_MUSE.equals(source);
    }

    /** The queued target in {@code section}, or null when nothing is pending. A missing source is a phone target. */
    public static DeferredNavEntry fromSection(JSONObject section) {
        if (section == null || !section.optBoolean("pending", false)) return null;
        boolean muse = SOURCE_MUSE.equals(section.optString("source", ""));
        double lat = section.optDouble("lat", Double.NaN);
        double lng = section.optDouble("lng", Double.NaN);
        long receivedAt = section.optLong("receivedAt", 0L);
        int offers = Math.max(0, section.optInt("offers", 0));
        String id = section.optString("entryId", "");
        if (!muse) {
            Object n = section.opt("name");
            String name = n == null ? DEFAULT_NAME : String.valueOf(n);
            return new DeferredNavEntry(id, SOURCE_PHONE, name, "", "", lat, lng, receivedAt, offers);
        }
        String label = cleanText(section.optString("label", ""), MAX_LABEL);
        String place = cleanText(section.optString("place", ""), MAX_PLACE);
        if (place.isEmpty() && validPoint(lat, lng)) place = coordsLine(lat, lng);
        return new DeferredNavEntry(id, SOURCE_MUSE, label.isEmpty() ? place : label, label, place,
                lat, lng, receivedAt, offers);
    }

    /** Every key a stored target has, so a new target leaves nothing of the old one behind. */
    public Map<String, Object> toValues() {
        Map<String, Object> v = new LinkedHashMap<String, Object>();
        v.put("pending", true);
        v.put("source", source);
        v.put("entryId", id);
        v.put("name", name);
        v.put("label", label);
        v.put("place", place);
        v.put("lat", lat);
        v.put("lng", lng);
        v.put("receivedAt", receivedAt);
        v.put("offers", offers);
        return v;
    }

    /** Nothing pending, and the last target's details gone. */
    public static Map<String, Object> clearedValues() {
        Map<String, Object> v = new LinkedHashMap<String, Object>();
        v.put("pending", false);
        v.put("source", "");
        v.put("entryId", "");
        v.put("name", "");
        v.put("label", "");
        v.put("place", "");
        v.put("lat", 0.0);
        v.put("lng", 0.0);
        v.put("receivedAt", 0L);
        v.put("offers", 0);
        return v;
    }

    /** How long this target waits: 12 h from Muse, {@code phoneExpiryHours} (1..72) from the phone. */
    public long ttlMs(int phoneExpiryHours) {
        return isMuse() ? MUSE_TTL_MS : Math.max(1, phoneExpiryHours) * 3_600_000L;
    }

    /** Too old to offer. A Muse target dated more than its lifetime ahead (a clock reset) is too. */
    public boolean expired(long nowMs, int phoneExpiryHours) {
        if (receivedAt <= 0L) return true;
        long age = nowMs - receivedAt;
        if (age > ttlMs(phoneExpiryHours)) return true;
        return isMuse() && -age > MUSE_TTL_MS;
    }

    public boolean hasValidPoint() {
        return validPoint(lat, lng);
    }

    /** Same rule as TelenavActions.validateCoordinates. */
    public static boolean validPoint(double lat, double lng) {
        return !Double.isNaN(lat) && !Double.isInfinite(lat) && lat >= -90.0 && lat <= 90.0
                && !Double.isNaN(lng) && !Double.isInfinite(lng) && lng >= -180.0 && lng <= 180.0;
    }

    /**
     * What to do with a Muse destination: queued for the next start while the car is off (or
     * OverDrive is hidden for a service visit), shown now in Park, else queued for the next Park.
     * {@code carOff} null (not known) counts as on, as the phone path does.
     */
    public static int decide(Boolean carOff, boolean hidden, int gear) {
        if (Boolean.TRUE.equals(carOff) || hidden) return QUEUE_FOR_START;
        return gear == PARKED ? SHOW_NOW : QUEUE_FOR_PARK;
    }

    /** The gear state with the speed: faster than walking pace is MOVING whatever the gear reads; NaN speed is unknown. */
    public static int withSpeed(int gear, double speedKmh) {
        return !Double.isNaN(speedKmh) && speedKmh > MOVING_KMH ? MOVING : gear;
    }

    /**
     * When a Muse destination waiting for Park is tried: once Park has held for {@link #PARK_SETTLE_MS}.
     * A stale reading neither starts nor ends the hold; moving ends it. After a failed try, the next one
     * waits until the car has moved and parked again. One per watcher thread.
     */
    public static final class ParkHold {
        private long parkedSinceMs = -1L;
        private boolean afterMove;

        /** One reading; true when a try is due now. */
        public boolean due(int state, long nowMs) {
            if (state == MOVING) {
                afterMove = false;
                parkedSinceMs = -1L;
                return false;
            }
            if (state != PARKED || afterMove) return false;
            if (parkedSinceMs < 0) parkedSinceMs = nowMs;
            return nowMs - parkedSinceMs >= PARK_SETTLE_MS;
        }

        /** The try failed: the next one after a move and a new Park. */
        public void failed() {
            afterMove = true;
            parkedSinceMs = -1L;
        }

        /** Watching paused (a hidden service visit): the hold starts again. */
        public void reset() {
            parkedSinceMs = -1L;
        }
    }

    /** What queuing a Muse destination did: its card is on screen now, or it waits; and the app Accept opens first. */
    public static final class Offer {
        public final boolean shown;
        public final String app;

        public Offer(boolean shown, String app) {
            this.shown = shown;
            this.app = app;
        }
    }

    /** Whether a Muse card the car drove away from goes back in the queue. */
    public static boolean mayRequeue(DeferredNavEntry shown, DeferredNavEntry queuedNow, long nowMs) {
        return shown != null && shown.isMuse() && queuedNow == null
                && shown.offers + 1 < MAX_OFFERS && !shown.expired(nowMs, 1);
    }

    /**
     * The app-process request that draws the card. A phone target sends what it always did
     * (name and point only); a Muse one adds what the card shows and the apps Accept tries, in order.
     */
    public JSONObject promptRequest(double kmNow, List<String> apps) {
        JSONObject o = new JSONObject();
        put(o, "op", "showNavPrompt");
        put(o, "name", name);
        put(o, "lat", lat);
        put(o, "lng", lng);
        if (!isMuse()) return o;
        put(o, "source", SOURCE_MUSE);
        put(o, "id", id);
        put(o, "place", place);
        put(o, "label", label);
        if (validKm(kmNow)) put(o, "km", Math.round(kmNow * 10.0) / 10.0);
        put(o, "apps", new JSONArray(cardApps(apps)));
        return o;
    }

    /** {@code apps} limited to the ones the card can open, without repeats; the geo: link when none is left. */
    static List<String> cardApps(List<String> apps) {
        List<String> out = new ArrayList<String>();
        if (apps != null) {
            for (String a : apps) {
                if (out.size() >= MAX_APPS) break;
                if (NavApps.isCardApp(a) && !out.contains(a)) out.add(a);
            }
        }
        if (out.isEmpty()) out.add(NavApps.APP_GEO);
        return out;
    }

    /** A Muse destination card as the app process received it. */
    public static final class Prompt {
        public final String id;
        public final String place;
        public final String label;
        /** What the navigation app is given as the name: the label, else the place. */
        public final String navName;
        public final double lat;
        public final double lng;
        /** Straight line from the car when the card was sent; NaN when the car had no fix. */
        public final double km;
        public final List<String> apps;

        Prompt(String id, String place, String label, double lat, double lng, double km, List<String> apps) {
            this.id = id;
            this.place = place;
            this.label = label;
            this.navName = label.isEmpty() ? place : label;
            this.lat = lat;
            this.lng = lng;
            this.km = km;
            this.apps = Collections.unmodifiableList(apps);
        }

        /** The label is shown under the place when it adds something. */
        public boolean showsLabel() {
            return !label.isEmpty() && !label.equalsIgnoreCase(place);
        }
    }

    /** The Muse card in a {@code showNavPrompt} request; null when it is not one or is unusable. */
    public static Prompt promptFrom(JSONObject req) {
        if (req == null || !SOURCE_MUSE.equals(req.optString("source", ""))) return null;
        double lat = req.optDouble("lat", Double.NaN);
        double lng = req.optDouble("lng", Double.NaN);
        if (!validPoint(lat, lng)) return null;
        String id = req.optString("id", "");
        if (!isSafeId(id)) return null;
        String label = cleanText(req.optString("label", ""), MAX_LABEL);
        String place = cleanText(req.optString("place", ""), MAX_PLACE);
        if (place.isEmpty()) place = coordsLine(lat, lng);
        double km = req.optDouble("km", Double.NaN);
        if (!validKm(km)) km = Double.NaN;
        List<String> apps = new ArrayList<String>();
        JSONArray a = req.optJSONArray("apps");
        if (a != null) {
            for (int i = 0; i < a.length() && i < 16; i++) {
                Object v = a.opt(i);
                if (v instanceof String) apps.add((String) v);
            }
        }
        return new Prompt(id, place, label, lat, lng, km, cardApps(apps));
    }

    /** 1..32 letters and digits. */
    public static boolean isSafeId(String id) {
        if (id == null || id.isEmpty() || id.length() > 32) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (!ok) return false;
        }
        return true;
    }

    private static boolean validKm(double km) {
        return !Double.isNaN(km) && !Double.isInfinite(km) && km >= 0.0 && km <= 25_000.0;
    }

    /** A point as the card shows it when nothing names it. */
    public static String coordsLine(double lat, double lng) {
        return String.format(Locale.US, "%.5f, %.5f", lat, lng);
    }

    /** The distance number on the card: one decimal under 10 km, whole km above. */
    public static String distanceText(double km, Locale locale) {
        double k = Math.max(0.1, km);
        Locale l = locale != null ? locale : Locale.US;
        return k < 10.0 ? String.format(l, "%.1f", k) : String.format(l, "%.0f", k);
    }

    /**
     * Untrusted text made safe to show as plain text: control characters and line breaks become
     * single spaces, invisible formatting characters (bidi overrides, zero-width space, BOM),
     * unassigned and private-use code points are dropped, spaces are collapsed and the ends
     * trimmed. At most {@code max} code points; a longer text ends with "…".
     */
    public static String cleanText(String raw, int max) {
        if (raw == null || max <= 0) return "";
        int[] kept = new int[max + 1];
        int n = 0;
        int visible = 0;
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length() && n <= max; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            boolean joiner = cp == 0x200C || cp == 0x200D; // ZWNJ / ZWJ shape some scripts and emoji
            if (!joiner && (type == Character.CONTROL || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || Character.isWhitespace(cp)
                    || Character.isSpaceChar(cp))) {
                pendingSpace = n > 0;
                continue;
            }
            if (!joiner && (type == Character.FORMAT || type == Character.UNASSIGNED
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE)) {
                continue;
            }
            if (pendingSpace) {
                kept[n++] = ' ';
                pendingSpace = false;
                if (n > max) break;
            }
            kept[n++] = cp;
            if (!joiner) visible++;
        }
        if (visible == 0) return "";
        if (n <= max) return new String(kept, 0, n);
        // Too long: max - 1 code points, without a trailing space, then the ellipsis.
        int end = max - 1;
        while (end > 0 && kept[end - 1] == ' ') end--;
        return new String(kept, 0, end) + "…";
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
