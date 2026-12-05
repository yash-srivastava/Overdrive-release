package com.overdrive.rails.log;

/**
 * Names and limits of core's "log" rails extension ({@link IRailsLog}): the OverDrive Launcher's own log lines, kept in
 * core's daemon log. A core that keeps no logs (an Alpha build, or one from before this extension) answers null for
 * it, and the launcher then sends nothing.
 */
public final class LogContract {
    private LogContract() {}

    /** The extension's name for {@code ILauncherRails.extension} and {@code RailsClient.addExtensionListener}. */
    public static final String EXTENSION = "log";

    /** Interface version; calls are only ever appended. */
    public static final int VERSION = 1;

    /** Lines per {@code write}; core drops the rest. */
    public static final int MAX_LINES = 64;

    /** Characters per line; core cuts the rest. */
    public static final int MAX_LINE_CHARS = 512;

    /** Level letters, as logcat prints them: a line reads "W/LauncherPhoto: photo import failed". */
    public static final char INFO = 'I';
    public static final char WARN = 'W';
    public static final char ERROR = 'E';

    /** The level letter {@code line} starts with ("W/…"), or 0 when it starts with none. */
    public static char levelOf(String line) {
        if (line == null || line.length() < 2 || line.charAt(1) != '/') return 0;
        char c = line.charAt(0);
        return c == INFO || c == WARN || c == ERROR ? c : 0;
    }
}
