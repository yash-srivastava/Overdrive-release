package com.overdrive.app.mcp;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

/**
 * Argument checks for tools. Every getter throws {@link Invalid} with a message the agent can act on;
 * the {@code /mcp} handler turns it into an {@code invalid_argument} tool error. Pure JVM.
 */
public final class McpArgs {

    /** A bad argument; the message is shown to the agent. */
    public static final class Invalid extends Exception {
        public Invalid(String message) {
            super(message);
        }
    }

    private McpArgs() {}

    /** Refuses keys the schema doesn't declare (schemas are {@code additionalProperties: false}). */
    public static void onlyKeys(JSONObject args, Set<String> allowed) throws Invalid {
        if (args == null) return;
        Iterator<String> it = args.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!allowed.contains(k)) throw new Invalid("Unknown argument '" + clip(k, 40) + "'");
        }
    }

    /** A trimmed string of 1..maxLen characters without control characters, or null when absent and optional. */
    public static String str(JSONObject args, String key, int maxLen, boolean required) throws Invalid {
        Object v = args == null ? null : args.opt(key);
        if (v == null || v == JSONObject.NULL) {
            if (required) throw new Invalid("'" + key + "' is required");
            return null;
        }
        if (!(v instanceof String)) throw new Invalid("'" + key + "' must be a string");
        String s = ((String) v).trim();
        if (s.isEmpty()) {
            if (required) throw new Invalid("'" + key + "' must not be empty");
            return null;
        }
        if (s.length() > maxLen) throw new Invalid("'" + key + "' is longer than " + maxLen + " characters");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || (c >= 0x2028 && c <= 0x2029)) {
                throw new Invalid("'" + key + "' contains control characters");
            }
        }
        return s;
    }

    /** One of {@code allowed} (case-insensitive, returned lower-case), or null when absent and optional. */
    public static String oneOf(JSONObject args, String key, Set<String> allowed, boolean required)
            throws Invalid {
        String s = str(args, key, 64, required);
        if (s == null) return null;
        String l = s.toLowerCase(Locale.ROOT);
        if (!allowed.contains(l)) {
            throw new Invalid("'" + key + "' must be one of " + allowed);
        }
        return l;
    }

    /** An integer in [min, max]; {@code fallback} when absent and optional. */
    public static int intIn(JSONObject args, String key, int min, int max, boolean required, int fallback)
            throws Invalid {
        Object v = args == null ? null : args.opt(key);
        if (v == null || v == JSONObject.NULL) {
            if (required) throw new Invalid("'" + key + "' is required");
            return fallback;
        }
        if (!(v instanceof Number)) throw new Invalid("'" + key + "' must be a number");
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || d != Math.rint(d)) throw new Invalid("'" + key + "' must be a whole number");
        if (d < min || d > max) throw new Invalid("'" + key + "' must be between " + min + " and " + max);
        return (int) d;
    }

    /** A finite number in [min, max]; {@code fallback} when absent and optional. */
    public static double numIn(JSONObject args, String key, double min, double max, boolean required,
                               double fallback) throws Invalid {
        Object v = args == null ? null : args.opt(key);
        if (v == null || v == JSONObject.NULL) {
            if (required) throw new Invalid("'" + key + "' is required");
            return fallback;
        }
        if (!(v instanceof Number)) throw new Invalid("'" + key + "' must be a number");
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new Invalid("'" + key + "' must be a finite number");
        if (d < min || d > max) throw new Invalid("'" + key + "' must be between " + min + " and " + max);
        return d;
    }

    /** A boolean; {@code fallback} when absent and optional. Strings are not accepted. */
    public static boolean bool(JSONObject args, String key, boolean required, boolean fallback) throws Invalid {
        Object v = args == null ? null : args.opt(key);
        if (v == null || v == JSONObject.NULL) {
            if (required) throw new Invalid("'" + key + "' is required");
            return fallback;
        }
        if (!(v instanceof Boolean)) throw new Invalid("'" + key + "' must be true or false");
        return (Boolean) v;
    }

    /**
     * An identifier safe to place in a route path segment: 1..64 of {@code [A-Za-z0-9_.-]}, not "." or "..".
     */
    public static String id(JSONObject args, String key, boolean required) throws Invalid {
        String s = str(args, key, 64, required);
        if (s == null) return null;
        if (!isSafeId(s)) throw new Invalid("'" + key + "' is not a valid id");
        return s;
    }

    public static boolean isSafeId(String s) {
        if (s == null || s.isEmpty() || s.length() > 64 || s.equals(".") || s.equals("..")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
