package com.overdrive.app.launcher;

/**
 * Re-lists the keep-alive accessibility service so the system binds it into the running app.
 *
 * <p>The system binds an enabled service only when the enabled list changes. On cars with BYD's
 * auto-start manager, an install re-blocks the app, and BYD's start gate then refuses that bind while
 * the app's process isn't running. A service listed before this process started can therefore stay
 * unbound for good. Run from the live process over its ADB shell, the re-list's bind passes the gate.
 *
 * <p>A pending or live binding is left alone: the system skips a component it is still binding, and
 * dropping the entry under it would leave the service bound but never initialised.
 */
final class AccessibilityRelist {

    static final String COMPONENT =
            "com.overdrive.app/com.overdrive.app.services.KeepAliveAccessibilityService";
    static final String SHORT_COMPONENT = "com.overdrive.app/.services.KeepAliveAccessibilityService";

    static final String DONE = "relist: done";
    static final String BINDING = "relist: binding";
    static final String BOUND = "relist: bound";
    static final String NOT_LISTED = "relist: not listed";
    static final String REMOVED = "remove: done";
    static final String ABSENT = "remove: not listed";

    private AccessibilityRelist() {
    }

    /**
     * A shell script that drops only this app's entry (either spelling) and keeps every other one, with
     * the same parse as {@link #script()}. The master switch is left alone. Prints {@link #REMOVED} or
     * {@link #ABSENT}.
     */
    static String removeScript() {
        return String.join("\n",
                "c='" + COMPONENT + "'",
                "s='" + SHORT_COMPONENT + "'",
                "cur=$(settings get secure enabled_accessibility_services 2>/dev/null)",
                "listed=0",
                "others=''",
                "IFS=':'",
                "for e in $cur; do",
                "  case \"$e\" in",
                "    \"$c\"|\"$s\") listed=1 ;;",
                "    ''|null) ;;",
                "    *) others=\"${others:+$others:}$e\" ;;",
                "  esac",
                "done",
                "unset IFS",
                "if [ \"$listed\" != 1 ]; then echo '" + ABSENT + "'; exit 0; fi",
                "if [ -n \"$others\" ]; then",
                "  settings put secure enabled_accessibility_services \"$others\"",
                "else",
                "  settings delete secure enabled_accessibility_services",
                "fi",
                "echo '" + REMOVED + "'");
    }

    /** The outcome line {@link #removeScript()} printed, or null when there is none. */
    static String removeOutcome(String output) {
        if (output == null) return null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (REMOVED.equals(trimmed) || ABSENT.equals(trimmed)) return trimmed;
        }
        return null;
    }

    /** A shell script (mksh/toybox); prints exactly one of the outcome lines. */
    static String script() {
        return String.join("\n",
                "c='" + COMPONENT + "'",
                "s='" + SHORT_COMPONENT + "'",
                "cur=$(settings get secure enabled_accessibility_services 2>/dev/null)",
                "listed=0",
                "others=''",
                "IFS=':'",
                "for e in $cur; do",
                "  case \"$e\" in",
                "    \"$c\"|\"$s\") listed=1 ;;",
                "    ''|null) ;;",
                "    *) others=\"${others:+$others:}$e\" ;;",
                "  esac",
                "done",
                "unset IFS",
                "if [ \"$listed\" != 1 ]; then echo '" + NOT_LISTED + "'; exit 0; fi",
                "if dumpsys accessibility 2>/dev/null | grep -F 'Binding services' | grep -q -F \"$c\"; then",
                "  echo '" + BINDING + "'; exit 0",
                "fi",
                "if dumpsys activity services \"$c\" 2>/dev/null | grep -q -F 'ServiceRecord{'; then",
                "  echo '" + BOUND + "'; exit 0",
                "fi",
                "if [ -n \"$others\" ]; then",
                "  settings put secure enabled_accessibility_services \"$others\"",
                "else",
                "  settings delete secure enabled_accessibility_services",
                "fi",
                // Two separate changes: the system compares the list it reads with the one it holds,
                // so a removal it hasn't read yet would make the re-add look like no change.
                "sleep 2",
                "settings put secure enabled_accessibility_services \"${others:+$others:}$c\"",
                "settings put secure accessibility_enabled 1",
                "echo '" + DONE + "'");
    }

    /** The outcome line {@link #script()} printed, or null when there is none. */
    static String outcome(String output) {
        if (output == null) return null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (DONE.equals(trimmed) || BINDING.equals(trimmed) || BOUND.equals(trimmed)
                    || NOT_LISTED.equals(trimmed)) {
                return trimmed;
            }
        }
        return null;
    }
}
