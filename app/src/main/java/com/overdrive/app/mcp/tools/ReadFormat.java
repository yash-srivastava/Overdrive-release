package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure helpers shared by the read tools: times, numbers, text. No Android or daemon types. */
public final class ReadFormat {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx", Locale.ROOT);
    private static final Pattern LINK = Pattern.compile(
            "(?i)\\b(?:https?://|www\\.)\\S+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    /** 2020-01-01: a wall-clock time before this comes from a head unit whose clock wasn't set. */
    static final long CLOCK_FLOOR_MS = 1_577_836_800_000L;

    /** Longest saved-place name in UTF-16 units: what set_destination(place) accepts. */
    public static final int PLACE_NAME_MAX = 100;

    private ReadFormat() {}

    static Set<String> keys(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    // ---- time ----

    /**
     * ISO-8601 with the zone's offset, whole seconds; null before {@link #CLOCK_FLOOR_MS} (no time
     * or one from a head unit whose clock wasn't set: a 2009 date would only mislead).
     */
    static String iso(long epochMs, ZoneId zone) {
        if (epochMs < CLOCK_FLOOR_MS) return null;
        return ISO.format(Instant.ofEpochMilli(epochMs).atZone(zone));
    }

    /**
     * An ISO-8601 time as epoch ms, or null when it isn't one. A time without an offset is read
     * in {@code zone} (the car's), a bare date as its local midnight.
     */
    static Long parseIso(String s, ZoneId zone) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() > 10 && t.charAt(10) == ' ') t = t.substring(0, 10) + 'T' + t.substring(11);
        try {
            return OffsetDateTime.parse(t).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(t).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(t).atZone(zone).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(t).atStartOfDay(zone).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        return null;
    }

    /** The optional {@code since} argument as epoch ms, or null when absent. */
    static Long since(JSONObject args, ZoneId zone) throws McpArgs.Invalid {
        String s = McpArgs.str(args, "since", 40, false);
        if (s == null) return null;
        Long ms = parseIso(s, zone);
        if (ms == null) {
            throw new McpArgs.Invalid("'since' must be an ISO-8601 time such as "
                    + "2026-12-20T09:30:00+05:30");
        }
        return ms;
    }

    /**
     * First instant strictly after {@code sinceMs} at whole-second precision: times are shown to
     * the second, so passing back a shown time must not return that item again.
     */
    static long afterSecond(long sinceMs) {
        return Math.floorDiv(sinceMs, 1000L) * 1000L + 1000L;
    }

    /** Whole seconds from {@code thenMs} to {@code nowMs}, never negative. */
    static long ageSec(long thenMs, long nowMs) {
        return Math.max(0L, (nowMs - thenMs) / 1000L);
    }

    // ---- numbers ----

    /** A finite number at {@code key}, else NaN. Booleans and strings are not numbers here. */
    static double num(JSONObject o, String key) {
        if (o == null) return Double.NaN;
        Object v = o.opt(key);
        if (!(v instanceof Number)) return Double.NaN;
        double d = ((Number) v).doubleValue();
        return Double.isNaN(d) || Double.isInfinite(d) ? Double.NaN : d;
    }

    /** {@link #num} kept only inside [min, max], else NaN. */
    static double numIn(JSONObject o, String key, double min, double max) {
        double d = num(o, key);
        return !Double.isNaN(d) && d >= min && d <= max ? d : Double.NaN;
    }

    /** A whole number at {@code key} inside [min, max], else null. */
    static Integer intIn(JSONObject o, String key, int min, int max) {
        double d = num(o, key);
        if (Double.isNaN(d) || d != Math.rint(d) || d < min || d > max) return null;
        return (int) d;
    }

    /** A JSON array slot as an int inside [min, max], else null. */
    static Integer slot(JSONArray a, int index, int min, int max) {
        if (a == null || index >= a.length()) return null;
        Object v = a.opt(index);
        if (!(v instanceof Number)) return null;
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || d != Math.rint(d) || d < min || d > max) return null;
        return (int) d;
    }

    static double round1(double d) {
        return Math.round(d * 10.0) / 10.0;
    }

    static double round2(double d) {
        return Math.round(d * 100.0) / 100.0;
    }

    static double round6(double d) {
        return Math.round(d * 1e6) / 1e6;
    }

    /** {@code value} at {@code key} when it is a real number; NaN is left out. */
    static void putNum(JSONObject o, String key, double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return;
        try {
            if (value == Math.rint(value) && Math.abs(value) < 1e15) {
                o.put(key, (long) value);
            } else {
                o.put(key, value);
            }
        } catch (Exception ignored) {
        }
    }

    static void put(JSONObject o, String key, Object value) {
        if (value == null) return;
        try {
            o.put(key, value);
        } catch (Exception ignored) {
        }
    }

    /** Adds {@code child} only when it has at least one member. */
    static void putObj(JSONObject o, String key, JSONObject child) {
        if (child != null && child.length() > 0) put(o, key, child);
    }

    // ---- geo ----

    /** Great-circle distance in metres. */
    static double distanceM(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6_371_000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    static boolean validCoordinates(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isNaN(lon) && !Double.isInfinite(lat)
                && !Double.isInfinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180
                && !(lat == 0.0 && lon == 0.0);
    }

    // ---- text ----

    /**
     * Car text for the agent: no control characters, links replaced (a body may carry a tunnel
     * or page address), whitespace collapsed, at most {@code max} characters. Empty → null.
     */
    static String text(String s, int max) {
        if (s == null) return null;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? ' ' : c);
        }
        String t = LINK.matcher(b).replaceAll("[link]");
        t = SPACES.matcher(t).replaceAll(" ").trim();
        if (t.isEmpty()) return null;
        if (t.length() > max) {
            int cut = max - 1;
            if (cut > 0 && Character.isHighSurrogate(t.charAt(cut - 1))) cut--;
            t = t.substring(0, Math.max(0, cut)) + "…";
        }
        return t;
    }

    /**
     * A saved place's name in the one form list_saved_places shows and set_destination(place)
     * matches (compare two of them case-insensitively): control and space characters collapsed to
     * one space, invisible format characters dropped, trimmed, then cut to at most
     * {@link #PLACE_NAME_MAX} UTF-16 units without splitting a character. Nothing else is
     * rewritten, so a listed name sent back always matches. Null when nothing is left.
     */
    public static String placeName(String raw) {
        if (raw == null) return null;
        StringBuilder b = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < raw.length() && b.length() <= PLACE_NAME_MAX + 2; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            boolean joiner = cp == 0x200C || cp == 0x200D; // ZWNJ / ZWJ shape some scripts and emoji
            if (!joiner && (type == Character.CONTROL || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || Character.isWhitespace(cp)
                    || Character.isSpaceChar(cp))) {
                space = b.length() > 0;
                continue;
            }
            if (!joiner && (type == Character.FORMAT || type == Character.UNASSIGNED
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE)) {
                continue;
            }
            if (space) b.append(' ');
            space = false;
            b.appendCodePoint(cp);
        }
        int end = Math.min(b.length(), PLACE_NAME_MAX);
        if (end < b.length() && Character.isHighSurrogate(b.charAt(end - 1))) end--;
        String t = b.substring(0, end).trim();
        return t.isEmpty() ? null : t;
    }

    /** Distinct non-null strings in first-seen order. */
    static List<String> distinct(List<String> in) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out;
    }
}
