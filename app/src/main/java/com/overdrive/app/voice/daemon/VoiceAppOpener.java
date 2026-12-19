package com.overdrive.app.voice.daemon;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Matches a spoken app name ("Open YouTube Music") to one of the installed launchable apps
 * reported by {@code AppLauncher.listLaunchableApps()}. Pure Java + org.json so it is JVM-testable.
 */
public final class VoiceAppOpener {

    /** The one app word stripped from a query's end; never from its start, so "apple" stays intact. */
    private static final String TRAILING = "app";
    /** Label prefix and substring matches need this many characters; a package-name match needs {@link #MIN_PACKAGE}. */
    private static final int MIN_CONTAINS = 3;
    private static final int MIN_PACKAGE = 4;
    /** Where the installed-app list starts in {@link #notFoundMessage}; the log cuts there. */
    static final String INSTALLED_APPS = " Installed apps: ";
    private static final int MAX_LABEL_CHARS = 40;
    private static final int MAX_LISTED_CHARS = 1500;

    /**
     * Cleaned query to a dot-bounded package FRAGMENT, so re-packaged builds match: an app whose
     * package has the fragment as a dot-delimited run of segments wins. "android.youtube" does not
     * match "com.example.android.apps.youtube.music" (".apps.youtube." is not ".android.youtube.").
     */
    private static final Map<String, String> ALIASES = buildAliases();

    private VoiceAppOpener() {}

    private static Map<String, String> buildAliases() {
        Map<String, String> aliases = new LinkedHashMap<>();
        for (String name : new String[] {"youtubemusic", "ytmusic"}) {
            aliases.put(name, "apps.youtube.music");
        }
        aliases.put("youtube", "android.youtube");
        for (String name : new String[] {"googlemaps", "maps", "map"}) {
            aliases.put(name, "apps.maps");
        }
        aliases.put("spotify", "spotify.music");
        return aliases;
    }

    /**
     * Canonicalizes (NFKC, so full-width letters and decomposed accents match their plain forms),
     * lowercases and keeps only letters, digits and combining marks (Thai, Hindi and Arabic vowels
     * are marks, so they survive). Spaces, punctuation and dots are dropped.
     */
    static String normalize(String s) {
        if (s == null) return "";
        String folded = Normalizer.normalize(s, Normalizer.Form.NFKC);
        String lower = folded.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)
                    || Character.getType(c) == Character.NON_SPACING_MARK
                    || Character.getType(c) == Character.COMBINING_SPACING_MARK) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Normalizes and strips a trailing app word. "app" is only stripped at the end,
     * never at the start, so "apple" stays intact.
     */
    static String cleanQuery(String query) {
        String q = normalize(query);
        if (q.endsWith(TRAILING) && q.length() > TRAILING.length()) {
            q = q.substring(0, q.length() - TRAILING.length());
        }
        return q;
    }

    /**
     * Dot-bounded fragment match: the fragment must appear as whole dot-delimited segments, so
     * "android.youtube" never matches "com.example.android.apps.youtube.music".
     */
    static boolean pkgMatchesFragment(String pkg, String fragment) {
        return !pkg.isEmpty() && ("." + pkg + ".").contains("." + fragment + ".");
    }

    /**
     * The chosen app object from {@code apps} (same reference) or null. An exact label match on
     * the unstripped query wins first (so "My App" finds the label "My App", which the stripped
     * query could not); among several equal labels the first in list order wins, except that for a
     * query with an alias the app whose package carries the alias fragment wins. Then aliases,
     * then exact stripped labels, prefixes, substrings and package-name matches, and within the
     * winning tier the shortest label wins (ties keep list order).
     */
    public static JSONObject match(String query, JSONArray apps) {
        String q = cleanQuery(query);
        if (q.isEmpty() || apps == null) return null;

        // An exact label match on the unstripped query: a name ending in "app" ("My App") must
        // still find its app, since cleanQuery would strip the word the label itself needs.
        String raw = normalize(query);
        JSONObject exact = null;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (app == null) continue;
            if (raw.equals(normalize(app.optString("label")))) {
                exact = app;
                break;
            }
        }
        if (exact != null) {
            String aliasFragment = ALIASES.get(q);
            if (aliasFragment != null) {
                for (int i = 0; i < apps.length(); i++) {
                    JSONObject app = apps.optJSONObject(i);
                    if (app == null) continue;
                    if (!raw.equals(normalize(app.optString("label")))) continue;
                    if (pkgMatchesFragment(app.optString("package"), aliasFragment)) return app;
                }
            }
            return exact;
        }

        String fragment = ALIASES.get(q);
        if (fragment != null) {
            JSONObject best = null;
            String bestPackage = null;
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                String pkg = app == null ? "" : app.optString("package");
                if (!pkgMatchesFragment(pkg, fragment)) continue;
                if (best == null || pkg.length() < bestPackage.length()) {
                    best = app;
                    bestPackage = pkg;
                }
            }
            if (best != null) return best;
        }

        boolean longEnough = q.length() >= MIN_CONTAINS;
        for (int tier = 0; tier < 4; tier++) {
            JSONObject best = null;
            int bestLength = Integer.MAX_VALUE;
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) continue;
                String pkg = app.optString("package");
                if (pkg.isEmpty()) continue;
                String label = normalize(app.optString("label"));
                boolean candidate;
                switch (tier) {
                    case 0:
                        candidate = label.equals(q);
                        break;
                    case 1:
                        candidate = longEnough && label.startsWith(q);
                        break;
                    case 2:
                        candidate = longEnough && label.contains(q);
                        break;
                    default:
                        candidate = q.length() >= MIN_PACKAGE && normalize(pkg).contains(q);
                        break;
                }
                if (!candidate) continue;
                if (best == null || label.length() < bestLength) {
                    best = app;
                    bestLength = label.length();
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /**
     * The failed-result message for the model: the base sentence, and when the car reports
     * labels, its installed app names so the model can recognise the app in any language and
     * call app.open again with that exact name.
     */
    static String notFoundMessage(String query, JSONArray apps) {
        String base = "No app called " + query + " is installed on the car.";
        StringBuilder list = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < (apps == null ? 0 : apps.length()); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (app == null) continue;
            String pkg = app.optString("package");
            String label = app.optString("label");
            label = label.replace('\n', ' ').replace('\r', ' ').replace(',', ' ').trim();
            if (label.isEmpty() || label.equals(pkg)) continue;
            // A name match() could never find (symbols or emoji only) is not listed.
            if (normalize(label).isEmpty()) continue;
            if (label.length() > MAX_LABEL_CHARS) label = label.substring(0, MAX_LABEL_CHARS);
            if (!seen.add(label)) continue;
            if (list.length() > 0 && list.length() + 2 + label.length() > MAX_LISTED_CHARS) break;
            if (list.length() > 0) list.append(", ");
            list.append(label);
        }
        if (list.length() == 0) return base;
        return base + INSTALLED_APPS + list
                + ". If one of these is the same app under another name or in another language, "
                + "call app.open again with that exact name; otherwise tell the driver it is not installed.";
    }

    /** The form of {@link #notFoundMessage} the field log records: the app names stay out of it. */
    static String notFoundLogMessage(String message) {
        int cut = message.indexOf(INSTALLED_APPS);
        return cut < 0 ? message : message.substring(0, cut).trim();
    }
}
