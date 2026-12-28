package com.overdrive.app.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One package's state in one user, as the shell's {@code dumpsys package <pkg>} prints it: for a user whose package
 * manager a shell-UID daemon can't have (another user below Android 11, where {@link ShellUser#context} falls back to
 * the daemon's own). Pure: the caller runs the command.
 */
public final class PackageDump {
    private static final Pattern INSTALLED = Pattern.compile("\\binstalled=(true|false)\\b");
    private static final Pattern ENABLED = Pattern.compile("\\benabled=(\\d+)\\b");

    private PackageDump() {}

    /**
     * {@code pkg}'s enabled state (PackageManager.COMPONENT_ENABLED_STATE_*) in {@code user} from {@code dump}: its
     * first "User N:" line (the package; a hidden system copy would follow) gives installed= and enabled=.
     * IllegalArgumentException only when the dump says it is not installed for {@code user} (installed=false) or at
     * all ("Unable to find package: pkg"); IllegalStateException for anything else it can't tell.
     */
    public static int enabledState(String dump, String pkg, int user) {
        String text = dump == null ? "" : dump;
        Matcher line = Pattern.compile("(?m)^\\s*User " + user + ": (.*)$").matcher(text);
        if (!line.find()) {
            if (!text.contains("Package [" + pkg + "]") && text.contains("Unable to find package: " + pkg)) {
                throw new IllegalArgumentException("Unknown package: " + pkg);
            }
            throw new IllegalStateException("no state for " + pkg + " in user " + user);
        }
        Matcher installed = INSTALLED.matcher(line.group(1));
        Matcher enabled = ENABLED.matcher(line.group(1));
        boolean said = installed.find();
        if (said && "false".equals(installed.group(1))) {
            throw new IllegalArgumentException("Not installed for user " + user + ": " + pkg);
        }
        if (!said || !enabled.find()) {
            throw new IllegalStateException("unreadable state for " + pkg + " in user " + user);
        }
        try {
            return Integer.parseInt(enabled.group(1));
        } catch (NumberFormatException garbled) {
            // (An IllegalArgumentException, which would read as "not installed".)
            throw new IllegalStateException("unreadable state for " + pkg + " in user " + user);
        }
    }
}
