package com.overdrive.rails.accent;

import androidx.annotation.Nullable;

/**
 * lv2-ambientaccent: core setting the OverDrive Launcher's accent, for the automation action "Launcher accent". Core
 * (the shell-UID daemon) calls the launcher's provider {@link #LAUNCHER_AUTHORITY} with {@link #METHOD_SET} and the
 * accent as the arg; Android starts the launcher's process for it when needed. The launcher saves the accent as if the
 * owner had picked it in Customise and answers with {@link #EXTRA_STATUS}. A launcher without the provider (older than
 * this contract) can't be reached, and core says so.
 *
 * <p>An accent is one of: {@link #AMBIENT} (match the car's ambient light again), one of the launcher's own colours
 * ({@link #PRESETS}), {@link #PAINT} (the car's paint), or any colour as {@code #RRGGBB} (one of the car's ambient
 * colours, say). Every one but {@link #AMBIENT} turns matching the ambient light off, as a pick in Customise does.
 */
public final class AccentContract {
    private AccentContract() {}

    /** This contract's version; methods, values and extras are only ever added. */
    public static final int VERSION = 1;

    /** The launcher's provider core calls; readable only with DUMP (the shell and the system). */
    public static final String LAUNCHER_AUTHORITY = "com.overdrive.launcher.accent";
    /** Provider call: set the accent (the arg, one of the values above). */
    public static final String METHOD_SET = "setAccent";

    /** Reply: int, a STATUS_* code. */
    public static final String EXTRA_STATUS = "status";
    /** Reply: int, the launcher's {@link #VERSION}. */
    public static final String EXTRA_VERSION = "version";
    /** Reply: boolean, the accent follows the car's ambient light now. */
    public static final String EXTRA_MATCHING = "matching";
    /** Reply: String, the accent the launcher keeps for when it doesn't follow the ambient light (a value above). */
    public static final String EXTRA_ACCENT = "accent";

    public static final int STATUS_OK = 0;
    /** The caller is not core (the shell UID). */
    public static final int STATUS_REFUSED = 1;
    /** Not an accent this launcher knows. */
    public static final int STATUS_INVALID = 2;

    /** Match the car's ambient light again. */
    public static final String AMBIENT = "ambient";
    /** The car's paint, as Customise's "match car paint". */
    public static final String PAINT = "paint";
    /** The launcher's own colours, by their Customise names (sky shows as Blue). */
    public static final String MINT = "mint", SKY = "sky", AMBER = "amber", CORAL = "coral", VIOLET = "violet",
            SILVER = "silver";
    public static final String[] PRESETS = {MINT, SKY, AMBER, CORAL, VIOLET, SILVER};

    /** {@code value} as the launcher reads it (a preset or keyword lower case, a colour {@code #RRGGBB}), or null. */
    @Nullable
    public static String normalise(@Nullable String value) {
        if (value == null) return null;
        String v = value.trim();
        if (v.length() == 7 && v.charAt(0) == '#') {
            for (int i = 1; i < 7; i++) if (Character.digit(v.charAt(i), 16) < 0) return null;
            return "#" + v.substring(1).toUpperCase(java.util.Locale.ROOT);
        }
        v = v.toLowerCase(java.util.Locale.ROOT);
        if (AMBIENT.equals(v) || PAINT.equals(v)) return v;
        for (String p : PRESETS) if (p.equals(v)) return v;
        return null;
    }

    /** Whether {@code value} is an accent ({@link #normalise} reads it). */
    public static boolean valid(@Nullable String value) {
        return normalise(value) != null;
    }

    /** The opaque ARGB of a {@code #RRGGBB} accent, else 0. */
    public static int colourOf(@Nullable String value) {
        String v = normalise(value);
        if (v == null || v.charAt(0) != '#') return 0;
        return 0xFF000000 | Integer.parseInt(v.substring(1), 16);
    }

    /** {@code argb} as an accent value, {@code #RRGGBB}. */
    public static String colour(int argb) {
        return String.format(java.util.Locale.ROOT, "#%06X", argb & 0xFFFFFF);
    }
}
