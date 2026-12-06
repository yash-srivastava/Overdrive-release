package com.overdrive.app.server.timeline;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.function.Supplier;

/**
 * Events mode: flags a lone dashcam clip that may still join its event, so clients can say so
 * instead of showing it as a clip of its own for good. A hint only; it never throws. Rows carry no
 * pair state, so in a filtered view a clip already paired to an unlisted owner can be flagged too.
 */
public final class PairPending {

    // Not enriched after this long: the clip is not waiting on the enricher any more.
    static final long UNENRICHED_MS = 15L * 60_000L;
    // UX spec: a clip "under about 90 s old" may still pair.
    static final long SETTLE_MS = 90_000L;

    private PairPending() {}

    /**
     * Puts {@code pairPending: true} on each grouped row that is a lone dvr_/dvr_p_ clip when it has
     * no span yet and a fresh stamp, its span ended under 90 s ago, or a 360 clip still being
     * written could own it.
     *
     * @param open the segments being written now ({@link RecordingSpanHints#openSegments()}); read
     *             at most once, and only when a row needs them, since that stats the writers' files
     */
    public static void mark(List<JSONObject> rows, Supplier<List<RecordingSpanHints.Live>> open,
                            long now) {
        if (rows == null) return;
        List<RecordingSpanHints.Live> segments = null;
        boolean read = false;
        for (JSONObject row : rows) {
            try {
                Boolean pending = settled(row, now);
                if (pending == null) {
                    if (!read) {
                        read = true;
                        segments = open != null ? open.get() : null;
                    }
                    pending = covered(row, segments);
                }
                if (pending) row.put("pairPending", true);
            } catch (Exception ignored) {
                // The row stays as it was.
            }
        }
    }

    /** The answer without the open segments, or null when only an open 360 clip can decide. */
    private static Boolean settled(JSONObject row, long now) throws Exception {
        JSONArray partners = row.optJSONArray("partners");
        if (partners == null || partners.length() > 0
                || PairRules.roleOf(row.optString("filename", null)) != PairRules.Role.FOLLOWER) {
            return false;
        }
        // Pairing needs both ends, so a span without an end is no span yet.
        if (!row.has("start") || !row.has("end")) {
            return recent(row.optLong("timestamp"), now, UNENRICHED_MS);
        }
        if (recent(row.getLong("end"), now, SETTLE_MS)) return true;
        return row.getLong("end") > row.getLong("start") ? null : Boolean.FALSE;
    }

    // PairRules' half rule, with the open clip ending after this one.
    private static boolean covered(JSONObject row, List<RecordingSpanHints.Live> open)
            throws Exception {
        if (open == null) return false;
        long start = row.getLong("start");
        long end = row.getLong("end");
        for (RecordingSpanHints.Live live : open) {
            if (live != null && PairRules.roleOf(live.fileName) == PairRules.Role.LEADER
                    && 2L * (end - Math.max(live.since, start)) >= end - start) {
                return true;
            }
        }
        return false;
    }

    // Within the window either way: a clip stamped in the future is not pending for good.
    private static boolean recent(long t, long now, long window) {
        return t > now - window && t < now + window;
    }
}
