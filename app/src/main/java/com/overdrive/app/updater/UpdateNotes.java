package com.overdrive.app.updater;

import androidx.annotation.Nullable;

import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * updnotice: what's new in a release, in at most {@link WidgetsState#UPDATE_LINES} plain lines, for the launcher's
 * update sheet. Read from the release body the updater already fetches, in the release notes' own markdown: each
 * bullet's bold title ("**Talk to OverDrive** — …"), else its words before the first dash or colon, else the bullet;
 * with no bullets, the heading's words after its colon. Pure.
 */
final class UpdateNotes {
    private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)\\]\\([^)]*\\)");
    private static final String[] SEPARATORS = {" — ", " – ", ": "};

    private UpdateNotes() {}

    /** The release's highlights from its notes {@code body}; none for a body with nothing to say. */
    static String[] highlights(@Nullable String body) {
        List<String> out = new ArrayList<>(WidgetsState.UPDATE_LINES);
        if (body == null) return new String[0];
        String[] rows = body.split("\r?\n");
        for (String raw : rows) {
            String text = bullet(raw.trim());
            if (text != null) add(out, title(text));
            if (out.size() == WidgetsState.UPDATE_LINES) break;
        }
        if (out.isEmpty()) {
            // no bullets: the first heading's words after its colon ("…Update v73.1: Faster cameras")
            for (String raw : rows) {
                String row = raw.trim();
                if (!row.startsWith("#")) continue;
                String heading = row.replaceFirst("^#+\\s*", "");
                int colon = heading.lastIndexOf(": ");
                add(out, colon >= 0 ? heading.substring(colon + 2) : heading);
                break;
            }
        }
        if (out.isEmpty()) {
            for (String raw : rows) {
                String row = raw.trim();
                if (row.isEmpty() || row.startsWith(">") || row.matches("[-*_=\\s]+")) continue;
                add(out, clean(row));
                break;
            }
        }
        return out.toArray(new String[0]);
    }

    /** A hash of {@code lines} (the launcher's notes key): 0 for none, never 0 for some. */
    static int hash(String[] lines) {
        if (lines == null || lines.length == 0) return 0;
        int h = String.join("\n", lines).hashCode();
        return h == 0 ? 1 : h;
    }

    /** A bullet's words, or null for a row that isn't one. */
    @Nullable
    private static String bullet(String row) {
        if (row.length() < 3) return null;
        char c = row.charAt(0);
        if ((c == '-' || c == '*' || c == '•') && row.charAt(1) == ' ') return row.substring(2).trim();
        return null;
    }

    /** A bullet's headline: its bold title, else its words before the first dash or colon, else all of it. */
    private static String title(String text) {
        if (text.startsWith("**")) {
            int close = text.indexOf("**", 2);
            if (close > 2) return clean(text.substring(2, close));
        }
        String plain = clean(text);
        if (plain == null) return null;
        int cut = -1;
        for (String s : SEPARATORS) {
            int i = plain.indexOf(s);
            if (i >= 0 && (cut < 0 || i < cut)) cut = i;
        }
        return cut >= 3 && cut <= 60 ? plain.substring(0, cut) : plain;
    }

    /** Markdown out (images, links to their words, bold, underline, code), as one plain line cut to size. */
    @Nullable
    private static String clean(String s) {
        String t = IMAGE.matcher(s).replaceAll("");
        t = LINK.matcher(t).replaceAll("$1");
        t = t.replace("**", "").replace("__", "").replace("`", "");
        return WidgetsContract.updateText(t, WidgetsContract.UPDATE_LINE_MAX);
    }

    private static void add(List<String> out, @Nullable String line) {
        if (line != null && !line.isEmpty() && !out.contains(line) && out.size() < WidgetsState.UPDATE_LINES) {
            out.add(line);
        }
    }
}
