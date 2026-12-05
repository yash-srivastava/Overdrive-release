package com.overdrive.app.rails.log;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.log.LogContract;

/** What {@link LauncherLogExtension} does to each launcher line before it writes it, kept apart for tests. */
final class LauncherLines {
    private LauncherLines() {}

    /** The daemon log level of a launcher line ("W/…" warns; no letter is info). */
    static DaemonLogger.Level levelOf(String line) {
        switch (LogContract.levelOf(line)) {
            case LogContract.ERROR: return DaemonLogger.Level.ERROR;
            case LogContract.WARN: return DaemonLogger.Level.WARN;
            default: return DaemonLogger.Level.INFO;
        }
    }

    /**
     * {@code line} cut to {@link LogContract#MAX_LINE_CHARS} characters, with line breaks and other control characters
     * as spaces, so one launcher line stays one line of the daemon log and can never pass for another tag's.
     */
    static String oneLine(String line) {
        int n = Math.min(line.length(), LogContract.MAX_LINE_CHARS);
        // Never end on half a surrogate pair.
        if (n < line.length() && n > 0 && Character.isHighSurrogate(line.charAt(n - 1))) n--;
        boolean clean = true;
        for (int i = 0; i < n && clean; i++) clean = !breaks(line.charAt(i));
        if (clean) return n == line.length() ? line : line.substring(0, n);
        char[] out = new char[n];
        for (int i = 0; i < n; i++) {
            char c = line.charAt(i);
            out[i] = breaks(c) ? ' ' : c;
        }
        return new String(out);
    }

    private static boolean breaks(char c) {
        return c < 0x20 || c == 0x7f || c == 0x85 || c == 0x2028 || c == 0x2029;
    }

    /** A fixed minute window: how many lines may still be written in it, and how many it dropped. */
    static final class MinuteCap {
        private final int limit;
        private final long windowMs;
        private long start = Long.MIN_VALUE;
        private int count;
        private int dropped;

        MinuteCap(int limit, long windowMs) {
            this.limit = limit;
            this.windowMs = windowMs;
        }

        /** Starts a new window once the current one is over; returns the lines the one that ended dropped. */
        int roll(long nowMs) {
            if (start != Long.MIN_VALUE && nowMs - start < windowMs) return 0;
            int ended = dropped;
            start = nowMs;
            count = 0;
            dropped = 0;
            return ended;
        }

        /** How many of {@code n} lines fit in this window; the rest count as dropped. */
        int take(int n) {
            int allowed = Math.max(0, Math.min(n, limit - count));
            count += allowed;
            dropped += n - allowed;
            return allowed;
        }
    }
}
