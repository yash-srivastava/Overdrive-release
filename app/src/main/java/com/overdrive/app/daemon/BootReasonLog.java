package com.overdrive.app.daemon;

import com.overdrive.app.logging.LogUploader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Logs why the head unit last booted, once per daemon process start.
 *
 * <p>Everything runs on one background-tier thread, so daemon start-up is never
 * delayed and nothing throws. On a fresh boot (system uptime under
 * {@link #FRESH_BOOT_SECONDS}) the caller can also ask for the tail of the
 * previous boot's kernel log from dropbox, once per boot, read after the system
 * reports boot completed so it stays out of the start-up burst.
 */
public final class BootReasonLog {

    static final long FRESH_BOOT_SECONDS = 600;
    static final int HISTORY_ENTRIES = 3;
    static final int KMSG_TAIL_LINES = 30;
    static final int KMSG_LINE_CHARS = 200;
    static final int VALUE_CHARS = 120;
    static final long KMSG_TIMEOUT_MS = 8_000;
    private static final long KMSG_DELAY_MS = 30_000;
    private static final long BOOT_COMPLETED_WAIT_MS = 180_000;
    private static final long BOOT_COMPLETED_POLL_MS = 5_000;
    private static final String KMSG_MARKER_NAME = ".overdrive_bootreason_kmsg";

    private static final String[] PROPS = {
            "sys.boot.reason",
            "ro.boot.bootreason",
            "persist.sys.boot.reason",
    };
    private static final String HISTORY_PROP = "persist.sys.boot.reason.history";
    private static final Pattern ENTRY_HEADER = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) SYSTEM_LAST_KMSG.*");
    private static final Pattern BARE_ADDRESS = Pattern.compile(
            "(?i)(?<![0-9a-f])[0-9a-f]{12}(?![0-9a-f])");

    private BootReasonLog() {}

    /** What one dropbox read returned. */
    static final class KmsgRead {
        String header;
        String firstLine;
        boolean timedOut;
        final List<String> tail = new ArrayList<>();
    }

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
            long elapsed = android.os.SystemClock.elapsedRealtime();
            double uptime = readUptimeSeconds();
            if (uptime < 0) uptime = elapsed / 1000.0;
            sink.accept(formatLine(who, values, history, uptime, elapsed));

            if (!withKmsg || uptime >= FRESH_BOOT_SECONDS) return;
            String bootId = readBootId();
            if (bootId != null && bootId.equals(readMarker())) return; // already read this boot
            waitForBootCompleted();
            Thread.sleep(KMSG_DELAY_MS);
            writeMarker(bootId);
            long bootStartMs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
            for (String line : describe(readLastKmsg(), bootStartMs)) sink.accept(line);
        } catch (Throwable t) {
            try {
                sink.accept("BootReason: unavailable (" + t.getClass().getSimpleName() + ")");
            } catch (Throwable ignored) {
                // nothing
            }
        }
    }

    /** Pure: the lines to log for one dropbox read. */
    static List<String> describe(KmsgRead r, long bootStartMs) {
        List<String> out = new ArrayList<>();
        if (r.timedOut) {
            out.add("BootReason: previous kernel log: dumpsys timed out after "
                    + (KMSG_TIMEOUT_MS / 1000) + " s");
            return out;
        }
        if (r.header == null) {
            out.add("BootReason: previous kernel log not in dropbox; dumpsys said: "
                    + clean(r.firstLine == null ? null : LogUploader.redactLine(r.firstLine)));
            return out;
        }
        out.add("BootReason: kernel log entry " + clean(r.header) + " (" + entryAge(r.header, bootStartMs)
                + "), last " + r.tail.size() + " lines:");
        for (String line : r.tail) out.add("BootReason:   " + line);
        return out;
    }

    /** Pure: where the entry's time sits against this boot's start. */
    static String entryAge(String header, long bootStartMs) {
        java.util.regex.Matcher m = ENTRY_HEADER.matcher(header == null ? "" : header);
        if (!m.matches()) return "entry time unknown";
        try {
            long at = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(m.group(1)).getTime();
            long sec = (at - bootStartMs) / 1000;
            return sec >= 0
                    ? "written " + sec + " s after this boot started"
                    : "written " + (-sec) + " s BEFORE this boot started: an earlier boot's";
        } catch (ParseException e) {
            return "entry time unknown";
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

    /** Kernel-log line as logged: upload redaction plus bare 12-digit addresses. */
    static String scrub(String line) {
        String s = LogUploader.redactLine(line);
        return BARE_ADDRESS.matcher(s).replaceAll("[REDACTED_MAC]");
    }

    /** Adds one line to a bounded tail buffer: skips blanks, scrubs, clips, drops the oldest. */
    static void pushTail(ArrayDeque<String> ring, String line, int max, int lineChars) {
        if (line == null) return;
        String s = line.trim();
        if (s.isEmpty()) return;
        ring.addLast(clip(scrub(s), lineChars));
        while (ring.size() > max) ring.removeFirst();
    }

    /** dropbox --print starts each entry with "yyyy-MM-dd HH:mm:ss SYSTEM_LAST_KMSG (...)". */
    static boolean isEntryHeader(String line) {
        return line != null && line.startsWith("20") && ENTRY_HEADER.matcher(line).matches();
    }

    /** Pure: folds dumpsys output into a read (newest entry's tail only). */
    static KmsgRead parse(Iterable<String> lines) {
        KmsgRead r = new KmsgRead();
        ArrayDeque<String> ring = new ArrayDeque<>(KMSG_TAIL_LINES + 1);
        for (String line : lines) feed(r, ring, line);
        r.tail.addAll(ring);
        return r;
    }

    private static void feed(KmsgRead r, ArrayDeque<String> ring, String line) {
        if (line == null) return;
        if (isEntryHeader(line)) {
            r.header = line.trim();
            ring.clear();
            return;
        }
        if (r.header == null) {
            if (r.firstLine == null && !line.trim().isEmpty()) r.firstLine = line.trim();
            return; // preamble or an error, not kernel log
        }
        pushTail(ring, line, KMSG_TAIL_LINES, KMSG_LINE_CHARS);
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

    private static void waitForBootCompleted() throws InterruptedException {
        long deadline = android.os.SystemClock.elapsedRealtime() + BOOT_COMPLETED_WAIT_MS;
        while (!"1".equals(getProp("sys.boot_completed"))
                && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(BOOT_COMPLETED_POLL_MS);
        }
    }

    private static String readBootId() {
        try {
            String id = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id")),
                    StandardCharsets.US_ASCII).replaceAll("[^A-Za-z0-9_-]", "");
            return id.isEmpty() ? null : id;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readMarker() {
        try {
            File f = new File(com.overdrive.app.util.ScratchRoot.path(KMSG_MARKER_NAME));
            if (!f.isFile() || f.length() > 128) return null;
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeMarker(String bootId) {
        if (bootId == null) return;
        try {
            Files.write(Paths.get(com.overdrive.app.util.ScratchRoot.path(KMSG_MARKER_NAME)), bootId.getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable ignored) {
            // Without the marker a restart in the first 10 min reads it again: bounded.
        }
    }

    /**
     * Streams {@code dumpsys dropbox --print SYSTEM_LAST_KMSG}, keeping only the
     * newest entry's last lines in memory. A watchdog kills the child at the timeout.
     */
    private static KmsgRead readLastKmsg() {
        KmsgRead r = new KmsgRead();
        Process p = null;
        AtomicBoolean killed = new AtomicBoolean(false);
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
                    if (!child.waitFor(KMSG_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        killed.set(true);
                        child.destroy();
                    }
                } catch (Throwable ignored) {
                    killed.set(true);
                    child.destroy();
                }
            }, "BootReasonLogKill");
            killer.setDaemon(true);
            killer.start();

            ArrayDeque<String> ring = new ArrayDeque<>(KMSG_TAIL_LINES + 1);
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) feed(r, ring, line);
            } catch (Throwable readFailed) {
                // The kill closes the stream; handled below.
            }
            r.tail.addAll(ring);
        } catch (Throwable t) {
            r.firstLine = "could not run dumpsys (" + t.getClass().getSimpleName() + ")";
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                    // nothing
                }
            }
        }
        r.timedOut = killed.get();
        return r;
    }
}
