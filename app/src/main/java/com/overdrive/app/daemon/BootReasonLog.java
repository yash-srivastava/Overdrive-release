package com.overdrive.app.daemon;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Logs why the head unit last booted, once per daemon process start.
 *
 * <p>Everything runs on one background-tier thread, so daemon start-up
 * is never delayed and nothing throws. On a fresh boot (system uptime under
 * {@link #FRESH_BOOT_SECONDS}) the caller can also ask for the tail of the
 * previous boot's kernel log from dropbox, read after a delay so it stays out
 * of the start-up burst.
 */
public final class BootReasonLog {

    static final long FRESH_BOOT_SECONDS = 600;
    static final int HISTORY_ENTRIES = 3;
    static final int KMSG_TAIL_LINES = 30;
    static final int KMSG_LINE_CHARS = 200;
    static final int VALUE_CHARS = 120;
    private static final long KMSG_DELAY_MS = 30_000;
    private static final long KMSG_TIMEOUT_MS = 8_000;

    private static final String[] PROPS = {
            "sys.boot.reason",
            "ro.boot.bootreason",
            "persist.sys.boot.reason",
    };
    private static final java.util.regex.Pattern ENTRY_HEADER = java.util.regex.Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} SYSTEM_LAST_KMSG.*");
    private static final String HISTORY_PROP = "persist.sys.boot.reason.history";

    private BootReasonLog() {}

    /**
     * Starts the background thread. {@code withKmsg} enables the fresh-boot
     * kernel-log tail; use it from one daemon only.
     */
    public static void logAsync(String who, boolean withKmsg, Consumer<String> sink) {
        try {
            DaemonThreads.thread("BootReasonLog", DaemonThreads.Work.HOUSEKEEPING,
                    () -> run(who, withKmsg, sink)).start();
        } catch (Throwable ignored) {
            // Logging only: never affect the daemon.
        }
    }

    private static void run(String who, boolean withKmsg, Consumer<String> sink) {
        try {
            String[] values = new String[PROPS.length];
            for (int i = 0; i < PROPS.length; i++) values[i] = getProp(PROPS[i]);
            String history = getProp(HISTORY_PROP);
            double uptime = readUptimeSeconds();
            long elapsed = android.os.SystemClock.elapsedRealtime();
            sink.accept(formatLine(who, values, history, uptime, elapsed));

            if (withKmsg && uptime >= 0 && uptime < FRESH_BOOT_SECONDS) {
                Thread.sleep(KMSG_DELAY_MS);
                String[] header = new String[1];
                List<String> tail = readLastKmsgTail(header);
                if (tail.isEmpty()) {
                    sink.accept("BootReason: previous boot's kernel log not available from dropbox");
                } else {
                    sink.accept("BootReason: previous boot's kernel log (" + clean(header[0])
                            + "), last " + tail.size() + " lines:");
                    for (String line : tail) sink.accept("BootReason:   " + line);
                }
            }
        } catch (Throwable t) {
            try {
                sink.accept("BootReason: unavailable (" + t.getClass().getSimpleName() + ")");
            } catch (Throwable ignored) {
                // nothing
            }
        }
    }

    /** Pure formatter for the one summary line. */
    static String formatLine(String who, String[] values, String history, double uptimeSec, long elapsedMs) {
        StringBuilder sb = new StringBuilder("BootReason: ");
        sb.append(who == null ? "daemon" : who);
        for (int i = 0; i < PROPS.length; i++) {
            String v = values != null && i < values.length ? values[i] : null;
            sb.append(' ').append(PROPS[i]).append('=').append(clean(v));
        }
        sb.append(" history=[").append(firstHistoryEntries(history, HISTORY_ENTRIES)).append(']');
        sb.append(" uptime=");
        if (uptimeSec < 0) sb.append('?');
        else sb.append(Math.round(uptimeSec)).append('s');
        sb.append(" elapsed=").append(elapsedMs / 1000).append('s');
        return sb.toString();
    }

    /** First {@code max} entries of the newline/space-separated history, joined by " | ". */
    static String firstHistoryEntries(String history, int max) {
        if (history == null) return "-";
        String trimmed = history.trim();
        if (trimmed.isEmpty()) return "-";
        String[] parts = trimmed.split("[\\r\\n]+|\\s+");
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (n == max) break;
            if (n > 0) sb.append(" | ");
            sb.append(clip(p, VALUE_CHARS));
            n++;
        }
        return n == 0 ? "-" : sb.toString();
    }

    static String clean(String v) {
        if (v == null) return "-";
        String s = v.replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? "-" : clip(s, VALUE_CHARS);
    }

    static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Parses the first field of /proc/uptime; -1 when unreadable. */
    static double parseUptime(String procUptime) {
        if (procUptime == null) return -1;
        String s = procUptime.trim();
        int sp = s.indexOf(' ');
        if (sp > 0) s = s.substring(0, sp);
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Adds one line to a bounded tail buffer: skips blanks, clips, drops the oldest. */
    static void pushTail(ArrayDeque<String> ring, String line, int max, int lineChars) {
        if (line == null) return;
        String s = line.trim();
        if (s.isEmpty()) return;
        ring.addLast(clip(s, lineChars));
        while (ring.size() > max) ring.removeFirst();
    }

    /** dropbox --print starts each entry with "yyyy-MM-dd HH:mm:ss SYSTEM_LAST_KMSG (...)". */
    static boolean isEntryHeader(String line) {
        return line != null && line.startsWith("20") && ENTRY_HEADER.matcher(line).matches();
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return v == null ? "" : v.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static double readUptimeSeconds() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/uptime"))) {
            return parseUptime(r.readLine());
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Streams {@code dumpsys dropbox --print SYSTEM_LAST_KMSG}, keeping only the
     * last lines in memory. A watchdog kills the child at the timeout.
     */
    private static List<String> readLastKmsgTail(String[] headerOut) {
        Process p = null;
        try {
            p = new ProcessBuilder("dumpsys", "dropbox", "--print", "SYSTEM_LAST_KMSG")
                    .redirectErrorStream(true)
                    .start();
            try {
                p.getOutputStream().close();
            } catch (Throwable ignored) {
                // nothing
            }
            final Process child = p;
            Thread killer = new Thread(() -> {
                try {
                    if (!child.waitFor(KMSG_TIMEOUT_MS, TimeUnit.MILLISECONDS)) child.destroy();
                } catch (Throwable ignored) {
                    child.destroy();
                }
            }, "BootReasonLogKill");
            killer.setDaemon(true);
            killer.start();

            ArrayDeque<String> ring = new ArrayDeque<>(KMSG_TAIL_LINES + 1);
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (isEntryHeader(line)) {
                        // A new dropbox entry starts: keep only the newest entry's tail.
                        headerOut[0] = line.trim();
                        ring.clear();
                        continue;
                    }
                    pushTail(ring, line, KMSG_TAIL_LINES, KMSG_LINE_CHARS);
                }
            }
            return new ArrayList<>(ring);
        } catch (Throwable t) {
            return new ArrayList<>();
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                    // nothing
                }
            }
        }
    }
}
