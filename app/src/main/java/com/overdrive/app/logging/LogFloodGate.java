package com.overdrive.app.logging;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Turns a high-rate stream of repeated log lines into state changes plus a periodic count (#1911).
 *
 * <p>Each event has a key (which line it is, e.g. an event id) and a value (what it says). An
 * event's own line is written when its key is new, when its value differs from the last one seen
 * for that key, or when the key has been silent for {@code quietGapMs} (so the start of each new
 * burst stays visible). Every other event is only counted, and the counts come out as one summary
 * line once {@code summaryWindowMs} has passed since the first uncounted repeat.
 *
 * <p>The summary is returned by the next {@link #offer} after the window ends, so a flood that
 * stops reports its tail with the next event of any key. Pure and clock-free (the caller passes a
 * monotonic {@code nowMs}) so it runs in JVM tests. Thread-safe.
 */
public final class LogFloodGate {

    /** What the caller should write for one event. */
    public static final class Verdict {
        /** Write this event's own line. */
        public final boolean log;
        /** When non-null, write this summary (before the event's own line). */
        public final String summary;

        Verdict(boolean log, String summary) {
            this.log = log;
            this.summary = summary;
        }
    }

    private static final Verdict LOG = new Verdict(true, null);
    private static final Verdict SKIP = new Verdict(false, null);

    private static final class KeyState {
        String value;
        long lastSeenMs;
        int suppressed;
    }

    private final long summaryWindowMs;
    private final long quietGapMs;
    private final Map<String, KeyState> keys;
    private int suppressedTotal;
    private long windowStartMs;

    public LogFloodGate(long summaryWindowMs, long quietGapMs, final int maxKeys) {
        this.summaryWindowMs = summaryWindowMs;
        this.quietGapMs = quietGapMs;
        // Bounded: the least recently seen key is forgotten, so it simply logs again next time.
        this.keys = new LinkedHashMap<String, KeyState>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, KeyState> eldest) {
                if (size() <= maxKeys) return false;
                suppressedTotal -= eldest.getValue().suppressed;
                return true;
            }
        };
    }

    public synchronized Verdict offer(String key, String value, long nowMs) {
        String summary = null;
        if (suppressedTotal > 0 && nowMs - windowStartMs >= summaryWindowMs) {
            summary = drainSummary(nowMs);
        }
        KeyState state = keys.get(key);
        boolean log;
        if (state == null) {
            state = new KeyState();
            keys.put(key, state);
            log = true;
        } else {
            log = !equal(state.value, value) || nowMs - state.lastSeenMs >= quietGapMs
                    || nowMs < state.lastSeenMs;
        }
        state.value = value;
        state.lastSeenMs = nowMs;
        if (!log) {
            if (suppressedTotal == 0) windowStartMs = nowMs;
            state.suppressed++;
            suppressedTotal++;
        }
        if (summary == null) return log ? LOG : SKIP;
        return new Verdict(log, summary);
    }

    /** "id=7 x312, raw x4 repeats in 61s" (keys in least-recently-seen order). */
    private String drainSummary(long nowMs) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, KeyState> e : keys.entrySet()) {
            KeyState s = e.getValue();
            if (s.suppressed == 0) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append(" x").append(s.suppressed);
            s.suppressed = 0;
        }
        sb.append(" repeats in ").append(Math.max(0L, nowMs - windowStartMs) / 1000L).append('s');
        suppressedTotal = 0;
        return sb.toString();
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
