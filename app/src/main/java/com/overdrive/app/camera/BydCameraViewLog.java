package com.overdrive.app.camera;

import java.util.Locale;

/**
 * What BYD's camera app ({@code com.byd.avc}) did, read back from the system's events log ({@code logcat -b events
 * -v epoch}), for {@link BydCameraViewWatch}'s lines.
 *
 * <p>Why the log and not BYD's broadcasts: a daemon can't receive broadcasts on Android 10. The activity manager refuses
 * its receiver ("Unable to find app for caller", every car log: "BYD ignition broadcast receiver could not be
 * registered", "Bar: no package watcher"), and it never delivers to a receiver without an app either
 * ({@code BroadcastQueue.deliverToRegisteredReceiverLocked}: "process gone or crashing"). It does log each of BYD's
 * view broadcasts, which BYD sends from the system user unprotected ({@code am_wtf ... Sending non-protected broadcast
 * byd.intent.action.AUTO_EXIT_PANO from system ...:com.byd.avc/1000}, the Seal's logcat of 2026-12-04), and every
 * create, relaunch and finish of BYD's camera view. A relaunch out of R is what makes BYD treat its view as opened by
 * hand, so it never closes by itself (REPORT M1); a create with no R is M2.
 *
 * <p>Pure: lines in, counts and a few words out.
 */
final class BydCameraViewLog {
    static final String PACKAGE = "com.byd.avc";

    static final int CREATED = 0;
    static final int RELAUNCHED = 1;
    static final int EXIT_PANO = 2;
    static final int FINISHED = 3;
    static final int PROCESS_STARTED = 4;
    static final int PROCESS_DIED = 5;
    static final int KINDS = 6;

    /** BYD sends each broadcast twice a few ms apart (the Seal's log): one event for the count. */
    static final long SAME_EVENT_MS = 500L;

    private static final String[] NAMES = {
            "view created", "relaunched", "AUTO_EXIT_PANO", "finished", "app process started", "app process died",
    };

    private final int[] count = new int[KINDS];
    private final long[] firstAt = new long[KINDS];
    private final long[] lastAt = new long[KINDS];
    /** Lines that looked like the log's (a time first): none means the log could not be read. */
    private int lines;

    void clear() {
        lines = 0;
        for (int k = 0; k < KINDS; k++) {
            count[k] = 0;
            firstAt[k] = 0L;
            lastAt[k] = 0L;
        }
    }

    int lines() {
        return lines;
    }

    int count(int kind) {
        return count[kind];
    }

    /** Wall-clock ms of the first {@code kind} counted, or -1. */
    long firstAt(int kind) {
        return count[kind] > 0 ? firstAt[kind] : -1L;
    }

    /**
     * One line of {@code logcat -b events -v epoch}, e.g.
     * {@code 1733300491.633   625  1645 I am_wtf  : [0,625,...,Sending non-protected broadcast
     * byd.intent.action.AUTO_EXIT_PANO from system 3770:com.byd.avc/1000 pkg com.byd.avc]}. Returns the kind counted,
     * or -1 for a line that is none of BYD's camera app's.
     */
    int add(String line) {
        if (line == null) return -1;
        if (startsWithDigit(line)) lines++;
        if (line.indexOf(PACKAGE) < 0) return -1;
        int kind = kindOf(line);
        if (kind < 0) return -1;
        long at = epochMsOf(line);
        if (at < 0L) return -1;
        if (count[kind] > 0 && at >= lastAt[kind] && at - lastAt[kind] < SAME_EVENT_MS) {
            lastAt[kind] = at;
            return kind;
        }
        if (count[kind] == 0) firstAt[kind] = at;
        count[kind]++;
        lastAt[kind] = at;
        return kind;
    }

    static int kindOf(String line) {
        if (line.contains(" am_wtf")) return line.contains("byd.intent.action.AUTO_EXIT_PANO") ? EXIT_PANO : -1;
        boolean activity = line.contains(PACKAGE + "/");
        if (activity && (line.contains(" am_relaunch_resume_activity") || line.contains(" am_relaunch_activity"))) {
            return RELAUNCHED;
        }
        if (activity && line.contains(" am_create_activity")) return CREATED;
        if (activity && line.contains(" am_finish_activity")) return FINISHED;
        if (line.contains(" am_proc_start") && line.contains("," + PACKAGE + ",")) return PROCESS_STARTED;
        if ((line.contains(" am_proc_died") || line.contains(" am_kill")) && line.contains("," + PACKAGE)) {
            return PROCESS_DIED;
        }
        return -1;
    }

    private static boolean startsWithDigit(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i < line.length() && Character.isDigit(line.charAt(i));
    }

    /** The line's time as wall-clock ms ({@code -v epoch}: seconds with a fraction first), or -1. */
    static long epochMsOf(String line) {
        int i = 0;
        int n = line.length();
        while (i < n && line.charAt(i) == ' ') i++;
        long seconds = 0L;
        int digits = 0;
        while (i < n && Character.isDigit(line.charAt(i)) && digits < 12) {
            seconds = seconds * 10L + (line.charAt(i) - '0');
            i++;
            digits++;
        }
        if (digits == 0 || i >= n || line.charAt(i) != '.') return -1L;
        i++;
        long millis = 0L;
        int fraction = 0;
        while (i < n && Character.isDigit(line.charAt(i))) {
            if (fraction < 3) millis = millis * 10L + (line.charAt(i) - '0');
            fraction++;
            i++;
        }
        if (fraction == 0) return -1L;
        for (int f = fraction; f < 3; f++) millis *= 10L;
        return seconds * 1000L + millis;
    }

    /**
     * What was counted, relative to {@code exitWallMs} (when R ended): e.g. "view created (-0.3 s), relaunched (+2.0
     * s), no AUTO_EXIT_PANO". AUTO_EXIT_PANO (BYD closing its view by itself) is always named, seen or not.
     */
    String describe(long exitWallMs) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < KINDS; k++) {
            if (count[k] == 0) {
                if (k == EXIT_PANO) b.append(b.length() > 0 ? ", " : "").append("no AUTO_EXIT_PANO");
                continue;
            }
            b.append(b.length() > 0 ? ", " : "").append(NAMES[k]);
            if (count[k] > 1) b.append(' ').append(count[k]).append('x');
            b.append(" (").append(count[k] > 1 ? "first " : "").append(signedSeconds(firstAt[k] - exitWallMs))
                    .append(')');
        }
        return b.toString();
    }

    /** "+2.0 s" / "-0.3 s". */
    static String signedSeconds(long ms) {
        return String.format(Locale.US, "%s%.1f s", ms < 0 ? "-" : "+", Math.abs(ms) / 1000.0);
    }
}
