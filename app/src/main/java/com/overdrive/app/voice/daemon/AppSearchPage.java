package com.overdrive.app.voice.daemon;

import java.util.regex.Pattern;

/** Opens the results page of an app that cannot be asked to play a search (YouTube, YouTube Music). */
final class AppSearchPage {

    private static final Pattern SAFE_PACKAGE = Pattern.compile("[A-Za-z0-9_.]+");

    private AppSearchPage() {
    }

    /** The results-page URI for the app, or null when it has no such page. */
    static String uriFor(String pkg, String query) {
        if (pkg == null || pkg.isEmpty()) return null;
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return null;
        String encoded = VoiceNavigator.encode(q);
        if (VoiceAppOpener.pkgMatchesFragment(pkg, "apps.youtube.music")) {
            return "https://music.youtube.com/search?q=" + encoded;
        }
        if (VoiceAppOpener.pkgMatchesFragment(pkg, "android.youtube")) {
            return "https://www.youtube.com/results?search_query=" + encoded;
        }
        return null;
    }

    /** The plain video app (not the music app). */
    static boolean isVideoApp(String pkg) {
        return pkg != null && VoiceAppOpener.pkgMatchesFragment(pkg, "android.youtube");
    }

    /** The {@code am start} command, both values single-quoted; null for an unsafe package. */
    static String command(String pkg, String uri) {
        if (pkg == null || uri == null) return null;
        if (!SAFE_PACKAGE.matcher(pkg).matches()) return null;
        return "am start -a android.intent.action.VIEW -f 0x10000000 -p '" + pkg
                + "' -d '" + uri + "'";
    }

    /** Opens the page; true when the command ran without an error. Never logs the query. */
    static boolean open(String pkg, String query) {
        String uri = uriFor(pkg, query);
        String cmd = command(pkg, uri);
        if (cmd == null) return false;
        String output = VoiceNavigator.runShell(cmd);
        return output != null && !output.contains("Error");
    }
}
