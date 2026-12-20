package com.overdrive.app.mcp.tools;

/** Pure parsers for the few /proc files get_health reads. Null/NaN on anything unexpected. */
final class ReadProc {

    /** Kernel clock ticks per second for /proc times (USER_HZ, 100 on Android). */
    static final double USER_HZ = 100.0;

    private ReadProc() {}

    /** {total, idle+iowait} ticks from the aggregate {@code cpu} line of /proc/stat. */
    static long[] cpuTicks(String stat) {
        if (stat == null) return null;
        for (String line : stat.split("\n")) {
            if (!line.startsWith("cpu ")) continue;
            String[] f = line.trim().split("\\s+");
            if (f.length < 5) return null;
            long total = 0L;
            long idle = 0L;
            try {
                // user nice system idle iowait irq softirq steal; guest time is already in user.
                for (int i = 1; i < f.length && i <= 8; i++) {
                    long v = Long.parseLong(f[i]);
                    if (v < 0) return null;
                    total += v;
                    if (i == 4 || i == 5) idle += v;
                }
            } catch (NumberFormatException e) {
                return null;
            }
            return new long[] {total, idle};
        }
        return null;
    }

    /** Busy share between two {@link #cpuTicks} samples, 0..100, NaN without a usable pair. */
    static double busyPercent(long[] before, long[] after) {
        if (before == null || after == null) return Double.NaN;
        long dt = after[0] - before[0];
        long di = after[1] - before[1];
        if (dt <= 0 || di < 0 || di > dt) return Double.NaN;
        return 100.0 * (dt - di) / dt;
    }

    /** First field of /proc/loadavg. */
    static double loadAvg1(String loadavg) {
        return firstNumber(loadavg);
    }

    /** First field of /proc/uptime (seconds since boot). */
    static double uptimeSec(String uptime) {
        return firstNumber(uptime);
    }

    /** {MemTotal, MemAvailable} in kB from /proc/meminfo (MemFree + Cached when MemAvailable is absent). */
    static long[] memInfoKb(String meminfo) {
        if (meminfo == null) return null;
        long total = -1L;
        long available = -1L;
        long free = -1L;
        long cached = -1L;
        for (String line : meminfo.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim();
            long kb = kb(line.substring(colon + 1));
            if (kb < 0) continue;
            switch (key) {
                case "MemTotal": total = kb; break;
                case "MemAvailable": available = kb; break;
                case "MemFree": free = kb; break;
                case "Cached": cached = kb; break;
                default: break;
            }
        }
        if (available < 0 && free >= 0) available = free + Math.max(0L, cached);
        if (total <= 0 || available < 0) return null;
        return new long[] {total, Math.min(available, total)};
    }

    /** Process start (field 22 of /proc/self/stat) in ticks since boot, -1 when unreadable. */
    static long startTicks(String selfStat) {
        if (selfStat == null) return -1L;
        int close = selfStat.lastIndexOf(')');
        if (close < 0 || close + 2 > selfStat.length()) return -1L;
        String[] f = selfStat.substring(close + 2).trim().split("\\s+");
        // f[0] is field 3 (state), so field 22 is f[19].
        if (f.length < 20) return -1L;
        try {
            long v = Long.parseLong(f[19]);
            return v >= 0 ? v : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Seconds this process has run, from /proc/self/stat and /proc/uptime; -1 when unknown. */
    static long processUptimeSec(String selfStat, String uptime) {
        long ticks = startTicks(selfStat);
        double up = uptimeSec(uptime);
        if (ticks < 0 || Double.isNaN(up)) return -1L;
        double sec = up - ticks / USER_HZ;
        return sec >= 0 ? (long) sec : -1L;
    }

    private static long kb(String value) {
        String v = value.trim();
        int space = v.indexOf(' ');
        if (space > 0) v = v.substring(0, space);
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static double firstNumber(String s) {
        if (s == null) return Double.NaN;
        String t = s.trim();
        int space = t.indexOf(' ');
        if (space > 0) t = t.substring(0, space);
        try {
            double d = Double.parseDouble(t);
            return Double.isNaN(d) || Double.isInfinite(d) || d < 0 ? Double.NaN : d;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}
