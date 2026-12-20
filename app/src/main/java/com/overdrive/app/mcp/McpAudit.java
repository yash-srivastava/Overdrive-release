package com.overdrive.app.mcp;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.daemon.DaemonThreads;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The car's log of agent requests, for the owner: who (token id and label, never the token), what (method,
 * tool), the outcome (ok, error code), how long it took, which link it came through, and a short summary.
 * The newest {@link #CAPACITY} live in memory; the file (owner-only, 0600) is written at most every 30 s and at
 * once on {@link #clear}. A lost write costs at most those 30 s. Never throws into a request.
 */
public final class McpAudit {

    public static final int CAPACITY = 500;
    static final int MAX_SUMMARY = 120;
    static final long WRITE_INTERVAL_MS = 30_000L;
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_ID = 16;
    private static final int MAX_METHOD = 40;
    private static final int MAX_TOOL = 48;
    private static final int MAX_CODE = 40;
    private static final int MAX_LINK = 16;
    /** "odm_" and this many token characters is redacted wherever it appears. */
    private static final int REDACT_MIN_RUN = 12;

    /** Makes a file owner-only; replaced in tests. */
    interface Chmod {
        void ownerOnly(String path) throws Exception;
    }

    /** Runs {@code task} once, {@code delayMs} from now; replaced in tests. */
    interface Scheduler {
        void schedule(Runnable task, long delayMs);
    }

    static volatile String file = ScratchRoot.path(".overdrive_mcp_audit.json");
    static volatile Chmod chmod = path -> android.system.Os.chmod(path, 0600);
    static volatile Scheduler scheduler = McpAudit::scheduleOnWorker;
    static volatile McpStore.LogSink logSink = message -> CameraDaemon.log("MCP: " + message);

    private static final class Entry {
        final long t;
        final String id;
        final String label;
        final String method;
        final String tool;
        final boolean ok;
        final String code;
        final long ms;
        final String link;
        final String summary;

        Entry(long t, String id, String label, String method, String tool, boolean ok, String code, long ms,
              String link, String summary) {
            this.t = t;
            this.id = id;
            this.label = label;
            this.method = method;
            this.tool = tool;
            this.ok = ok;
            this.code = code;
            this.ms = ms;
            this.link = link;
            this.summary = summary;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("t", t)
                    .put("id", orNull(id))
                    .put("label", orNull(label))
                    .put("m", orNull(method))
                    .put("tool", orNull(tool))
                    .put("ok", ok)
                    .put("code", orNull(code))
                    .put("ms", ms)
                    .put("link", orNull(link))
                    .put("s", orNull(summary));
        }

        /** Null when the row isn't an entry; text is cleaned again, as on {@link #record}. */
        static Entry fromJson(JSONObject o) {
            if (o == null) return null;
            Object t = o.opt("t");
            Object ok = o.opt("ok");
            Object ms = o.opt("ms");
            if (!(t instanceof Number) || !(ok instanceof Boolean)) return null;
            return new Entry(((Number) t).longValue(), clean(text(o, "id"), MAX_ID),
                    clean(text(o, "label"), McpStore.MAX_LABEL), clean(text(o, "m"), MAX_METHOD),
                    clean(text(o, "tool"), MAX_TOOL), (Boolean) ok, clean(text(o, "code"), MAX_CODE),
                    ms instanceof Number ? Math.max(0L, ((Number) ms).longValue()) : 0L,
                    clean(text(o, "link"), MAX_LINK), clean(text(o, "s"), MAX_SUMMARY));
        }
    }

    private static final Object LOCK = new Object();
    /** Held across a whole write, so writes land in order; taken before LOCK, never inside it. */
    private static final Object WRITE_LOCK = new Object();

    // Guarded by LOCK. Oldest first.
    private static final ArrayDeque<Entry> ring = new ArrayDeque<>();
    private static boolean loaded;
    private static boolean dirty;
    private static boolean flushPending;
    private static boolean wroteOnce;
    private static long lastWriteNanos;
    private static String reportedProblem;

    private static ScheduledThreadPoolExecutor worker;

    private McpAudit() {}

    /**
     * One request. {@code tokenId}/{@code label} are null when no token was accepted; {@code method} is the
     * JSON-RPC method; {@code code} an {@link McpErrors} code or HTTP-level reason, null when ok; {@code link}
     * a {@code McpCallContext.LINK_*}; {@code summary} a short line, clipped to 120 characters.
     */
    public static void record(String tokenId, String label, String method, String tool, boolean ok, String code,
                              long latencyMs, String link, String summary) {
        try {
            Entry e = new Entry(System.currentTimeMillis(), clean(tokenId, MAX_ID),
                    clean(label, McpStore.MAX_LABEL), clean(method, MAX_METHOD), clean(tool, MAX_TOOL), ok,
                    clean(code, MAX_CODE), Math.max(0L, latencyMs), clean(link, MAX_LINK),
                    clean(summary, MAX_SUMMARY));
            synchronized (LOCK) {
                loadLocked();
                ring.addLast(e);
                while (ring.size() > CAPACITY) ring.removeFirst();
                dirty = true;
                scheduleLocked();
            }
        } catch (Throwable ignored) {
            // The log never affects a request.
        }
    }

    /**
     * Up to {@code limit} entries, newest first: {@code {t, id, label, m, tool, ok, code, ms, link, s}}, with
     * {@code t} in epoch milliseconds, {@code ms} the latency, and null for a missing text.
     */
    public static JSONArray list(int limit) {
        JSONArray out = new JSONArray();
        int n = Math.max(0, Math.min(CAPACITY, limit));
        synchronized (LOCK) {
            loadLocked();
            Iterator<Entry> it = ring.descendingIterator();
            while (it.hasNext() && out.length() < n) {
                try {
                    out.put(it.next().toJson());
                } catch (JSONException skipped) {
                    // A row that can't be shown is left out.
                }
            }
        }
        return out;
    }

    /** Empties the log, in memory and on disk at once. False when the file couldn't be written. */
    public static boolean clear() {
        synchronized (WRITE_LOCK) {
            synchronized (LOCK) {
                ring.clear();
                loaded = true;
                dirty = false;
            }
            boolean ok = write("{\"v\":1,\"entries\":[]}");
            synchronized (LOCK) {
                wroteOnce = true;
                lastWriteNanos = System.nanoTime();
                // Written with the next entry instead.
                if (!ok) dirty = true;
            }
            return ok;
        }
    }

    /**
     * Writes what isn't on disk yet. The worker runs it unforced: too soon after the last write, it waits for
     * the rest of the interval. Tests force it.
     */
    static void flush(boolean force) {
        synchronized (WRITE_LOCK) {
            String content;
            synchronized (LOCK) {
                flushPending = false;
                if (!dirty) return;
                if (!force && delayMs(wroteOnce, sinceLastWriteMsLocked()) > 0L) {
                    scheduleLocked();
                    return;
                }
                try {
                    content = serializeLocked();
                } catch (Throwable t) {
                    return;
                }
                dirty = false;
            }
            boolean ok = write(content);
            synchronized (LOCK) {
                wroteOnce = true;
                lastWriteNanos = System.nanoTime();
                // A failed write is retried with the next entry, not in a loop.
                if (!ok) dirty = true;
            }
        }
    }

    /** Nothing written for a while: soon. Otherwise once the interval has passed since the last write. */
    static long delayMs(boolean wroteOnce, long sinceLastWriteMs) {
        if (!wroteOnce || sinceLastWriteMs < 0L || sinceLastWriteMs >= WRITE_INTERVAL_MS) return 0L;
        return WRITE_INTERVAL_MS - sinceLastWriteMs;
    }

    private static long sinceLastWriteMsLocked() {
        return (System.nanoTime() - lastWriteNanos) / 1_000_000L;
    }

    private static void scheduleLocked() {
        if (flushPending) return;
        long delay = delayMs(wroteOnce, sinceLastWriteMsLocked());
        flushPending = true;
        try {
            scheduler.schedule(() -> flush(false), delay);
        } catch (Throwable t) {
            // Tried again with the next entry.
            flushPending = false;
        }
    }

    private static void scheduleOnWorker(Runnable task, long delayMs) {
        ScheduledThreadPoolExecutor w;
        synchronized (McpAudit.class) {
            if (worker == null) {
                worker = new ScheduledThreadPoolExecutor(1,
                        DaemonThreads.factory("McpAudit", DaemonThreads.Work.HOUSEKEEPING));
                // No thread is kept while agents are quiet.
                worker.setKeepAliveTime(60L, TimeUnit.SECONDS);
                worker.allowCoreThreadTimeOut(true);
            }
            w = worker;
        }
        w.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }

    private static String serializeLocked() throws JSONException {
        JSONArray rows = new JSONArray();
        for (Entry e : ring) rows.put(e.toJson());
        return new JSONObject().put("v", 1).put("entries", rows).toString();
    }

    // An unreadable or damaged file starts an empty log (replaced by the next write); never a crash.
    private static void loadLocked() {
        if (loaded) return;
        loaded = true;
        File f = new File(file);
        if (!f.exists()) return;
        try {
            if (f.length() > MAX_FILE_BYTES) throw new IllegalStateException("too large");
            JSONArray rows = new JSONObject(readFile(f)).optJSONArray("entries");
            if (rows == null) throw new IllegalStateException("no entries");
            int from = Math.max(0, rows.length() - CAPACITY);
            for (int i = from; i < rows.length(); i++) {
                Entry e = Entry.fromJson(rows.optJSONObject(i));
                if (e != null) ring.addLast(e);
            }
        } catch (Throwable t) {
            ring.clear();
            problem("Agent activity log unreadable; starting a new one");
        }
    }

    private static String readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_FILE_BYTES) throw new IllegalStateException("too large");
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // Owner-only (0600), written whole then renamed in. Called with WRITE_LOCK held, never LOCK.
    private static boolean write(String content) {
        String path = file;
        File f = new File(path);
        File tmp = new File(path + ".tmp");
        try {
            tmp.delete();
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                chmod.ownerOnly(tmp.getPath());
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
                problem("Agent activity log couldn't be saved");
                return false;
            }
            synchronized (LOCK) {
                reportedProblem = null;
            }
            return true;
        } catch (Throwable t) {
            tmp.delete();
            problem("Agent activity log couldn't be saved: " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Printable text, agent tokens redacted, clipped to {@code max} characters (an ellipsis marks a cut);
     * null for null or blank.
     */
    static String clean(String s, int max) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\t' || cp == '\n' || cp == '\r') {
                sb.append(' ');
            } else if (McpStore.printable(cp)) {
                sb.appendCodePoint(cp);
            }
        }
        String text = redactTokens(sb.toString()).trim();
        if (text.isEmpty()) return null;
        if (text.length() <= max) return text;
        int cut = Math.max(0, max - 1);
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + "…";
    }

    /** Anything shaped like an agent token becomes "odm_…", so a summary can't carry one into the log. */
    static String redactTokens(String s) {
        int at = s.indexOf(McpStore.TOKEN_PREFIX);
        if (at < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        int from = 0;
        while (at >= 0) {
            int end = at + McpStore.TOKEN_PREFIX.length();
            while (end < s.length() && McpStore.base64Url(s.charAt(end))) end++;
            if (end - at - McpStore.TOKEN_PREFIX.length() >= REDACT_MIN_RUN) {
                sb.append(s, from, at).append(McpStore.TOKEN_PREFIX).append('…');
                from = end;
            }
            at = s.indexOf(McpStore.TOKEN_PREFIX, end);
        }
        return sb.append(s, from, s.length()).toString();
    }

    private static Object orNull(String s) {
        return s == null ? JSONObject.NULL : s;
    }

    private static String text(JSONObject o, String key) {
        Object v = o.opt(key);
        return v instanceof String ? (String) v : null;
    }

    private static void problem(String message) {
        synchronized (LOCK) {
            if (message.equals(reportedProblem)) return;
            reportedProblem = message;
        }
        try {
            logSink.line(message);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Tests only: keep the log in {@code path} with no Android calls and no background writes
     * ({@code flush(true)} writes); null restores the real log. Starts from what that file holds.
     */
    public static void useForTest(String path) {
        synchronized (WRITE_LOCK) {
            if (path == null) {
                file = ScratchRoot.path(".overdrive_mcp_audit.json");
                chmod = p -> android.system.Os.chmod(p, 0600);
                scheduler = McpAudit::scheduleOnWorker;
                logSink = message -> CameraDaemon.log("MCP: " + message);
            } else {
                file = path;
                chmod = p -> { };
                scheduler = (task, delayMs) -> { };
                logSink = message -> { };
            }
            resetForTest();
        }
    }

    /** Tests only: forget the in-memory log (the file stays). */
    static void resetForTest() {
        synchronized (LOCK) {
            ring.clear();
            loaded = false;
            dirty = false;
            flushPending = false;
            wroteOnce = false;
            lastWriteNanos = 0L;
            reportedProblem = null;
        }
    }
}
