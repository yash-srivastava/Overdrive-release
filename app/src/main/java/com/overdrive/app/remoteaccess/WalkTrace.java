package com.overdrive.app.remoteaccess;

import java.util.ArrayDeque;
import java.util.Locale;

/** The readings before a parked phone dropped, for one log line. Time, signal and power only. */
public final class WalkTrace {
    private static final int MAX = 40, NO_SIGNAL = Integer.MIN_VALUE;
    private static final long QUIET_MS = 30_000;
    private final ArrayDeque<long[]> readings = new ArrayDeque<>();
    private long loggedAt = -1;

    /**
     * @param link true connected, false disconnected, null when the reading couldn't tell
     * @return the line for the first reading after the phone dropped, otherwise null
     */
    public String note(long at, Boolean link, Integer raw, int power) {
        if (power > 0) {
            readings.clear();
            return null;
        }
        if (link == null) return null;
        if (link) {
            readings.addLast(new long[]{at, raw == null ? NO_SIGNAL : raw, power});
            if (readings.size() > MAX) readings.removeFirst();
            return null;
        }
        String line = null;
        if (readings.size() >= 3 && (loggedAt < 0 || at - loggedAt >= QUIET_MS)) {
            StringBuilder text = new StringBuilder();
            for (long[] reading : readings) {
                if (text.length() > 0) text.append(' ');
                text.append(String.format(Locale.US, "%.1f:", (reading[0] - at) / 1000.0))
                        .append(reading[1] == NO_SIGNAL ? "-" : String.valueOf(reading[1]))
                        .append(reading[2] == 0 ? "" : "?");
            }
            line = text.toString();
            loggedAt = at;
        }
        readings.clear();
        return line;
    }
}
