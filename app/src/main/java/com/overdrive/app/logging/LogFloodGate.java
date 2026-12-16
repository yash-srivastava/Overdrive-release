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
 * <p>Optionally ({@code minChangeIntervalMs} > 0) a key whose value keeps changing logs at most one
 * change per that interval: a change inside it is counted too (and named in the summary), and the
 * first event after the interval logs if its value differs from the last one logged. A key's first
 * event and the first event after a quiet gap always log. With 0 every change logs.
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
        String loggedValue;
        long lastSeenMs;
        long lastLoggedMs;
        int suppressed;
        int suppressedChanges;
    }

    private final long summaryWindowMs;
    private final long quietGapMs;
    private final long minChangeIntervalMs;
    private final Map<String, KeyState> keys;
    private int suppressedTotal;
    private long windowStartMs;

    public LogFloodGate(long summaryWindowMs, long quietGapMs, final int maxKeys) {
        this(summaryWindowMs, quietGapMs, 0L, maxKeys);
    }

    /**
     * @param minChangeIntervalMs least time between two logged value changes of one key (0 logs
     *     every change)
     */
    public LogFloodGate(long summaryWindowMs, long quietGapMs, long minChangeIntervalMs,
            final int maxKeys) {
        this.summaryWindowMs = summaryWindowMs;
        this.quietGapMs = quietGapMs;
        this.minChangeIntervalMs = Math.max(0L, minChangeIntervalMs);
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
        boolean changed = false;
        if (state == null) {
            state = new KeyState();
            keys.put(key, state);
            log = true;
        } else {
            changed = !equal(state.value, value);
            // Compared with the last LOGGED value, so a change held back by the interval still
            // logs once the interval is over. With no interval the two values never differ.
            boolean loggableChange = !equal(state.loggedValue, value)
                    && (minChangeIntervalMs == 0L
                        || nowMs - state.lastLoggedMs >= minChangeIntervalMs);
            log = loggableChange || nowMs - state.lastSeenMs >= quietGapMs
                    || nowMs < state.lastSeenMs;
        }
        state.value = value;
        state.lastSeenMs = nowMs;
        if (log) {
            state.loggedValue = value;
            state.lastLoggedMs = nowMs;
        } else {
            if (suppressedTotal == 0) windowStartMs = nowMs;
            state.suppressed++;
            if (changed) state.suppressedChanges++;
            suppressedTotal++;
        }
        if (summary == null) return log ? LOG : SKIP;
        return new Verdict(log, summary);
    }

    /**
     * "id=7 x312, raw x4 repeats in 61s" (keys in least-recently-seen order); a key with changes
     * held back by the change interval reads "id=7 x312 (98 changed)".
     */
    private String drainSummary(long nowMs) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, KeyState> e : keys.entrySet()) {
            KeyState s = e.getValue();
            if (s.suppressed == 0) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append(" x").append(s.suppressed);
            if (s.suppressedChanges > 0) {
                sb.append(" (").append(s.suppressedChanges).append(" changed)");
            }
            s.suppressed = 0;
            s.suppressedChanges = 0;
        }
        sb.append(" repeats in ").append(Math.max(0L, nowMs - windowStartMs) / 1000L).append('s');
        suppressedTotal = 0;
        return sb.toString();
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
