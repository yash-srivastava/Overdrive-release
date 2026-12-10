package com.overdrive.app.server.timeline;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class PairPendingTest {
    private static final long NOW = 1_796_135_520_000L;   // 2026-12-01 14:32:00 UTC
    private static final List<RecordingSpanHints.Live> NONE = Collections.emptyList();

    @Test
    public void unenrichedClipIsPendingWhileItsStampIsFresh() throws Exception {
        assertTrue(pending(lone("dvr_a.mp4", NOW - 14 * 60_000L), NONE));
        assertTrue(pending(lone("dvr_p_a.mp4", NOW - 60_000L), NONE));
        assertFalse(pending(lone("dvr_a.mp4", NOW - 16 * 60_000L), NONE));
        // A clip stamped far in the future is not pending for good.
        assertFalse(pending(lone("dvr_a.mp4", NOW + 16 * 60_000L), NONE));
        // A span without an end cannot pair yet either.
        assertTrue(pending(lone("dvr_a.mp4", NOW - 60_000L).put("start", NOW - 60_000L), NONE));
    }

    @Test
    public void spanIsPendingForNinetySecondsAfterItEnds() throws Exception {
        assertTrue(pending(spanned("dvr_a.mp4", NOW - 90_000L, NOW - 30_000L), NONE));
        assertTrue(pending(spanned("dvr_a.mp4", NOW - 140_000L, NOW - 80_000L), NONE));
        assertFalse(pending(spanned("dvr_a.mp4", NOW - 160_000L, NOW - 100_000L), NONE));
        assertFalse(pending(spanned("dvr_a.mp4", NOW - 660_000L, NOW - 600_000L), NONE));
    }

    @Test
    public void openLeaderThatCouldOwnTheClipKeepsItPending() throws Exception {
        long start = NOW - 600_000L, end = start + 60_000L;
        // Covering 54 s of 60 s passes the half rule; the 6 s tail does not.
        assertTrue(pending(spanned("dvr_a.mp4", start, end), open("cam_b.mp4", start + 6_000L)));
        assertTrue(pending(spanned("dvr_a.mp4", start, end), open("event_b.mp4", start - 6_000L)));
        assertTrue(pending(spanned("dvr_a.mp4", start, end), open("cam_b.mp4", start + 30_000L)));
        assertFalse(pending(spanned("dvr_a.mp4", start, end), open("cam_b.mp4", start + 54_000L)));
        assertFalse(pending(spanned("dvr_a.mp4", start, end), open("cam_b.mp4", end)));
        // An open dashcam clip never owns one.
        assertFalse(pending(spanned("dvr_a.mp4", start, end), open("dvr_b.mp4", start)));
        assertFalse(pending(spanned("dvr_a.mp4", start, end), null));
    }

    @Test
    public void openSegmentsAreReadOnlyWhenARowNeedsThemAndOnce() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        Supplier<List<RecordingSpanHints.Live>> open = () -> {
            reads.incrementAndGet();
            return NONE;
        };
        // Settled by its stamp or its span end, or not a lone dashcam clip: no file checks.
        PairPending.mark(Arrays.asList(lone("dvr_a.mp4", NOW - 60_000L),
                spanned("dvr_b.mp4", NOW - 90_000L, NOW - 30_000L),
                spanned("cam_c.mp4", NOW - 660_000L, NOW - 600_000L)), open, NOW);
        PairPending.mark(Collections.emptyList(), open, NOW);
        assertEquals(0, reads.get());
        long start = NOW - 660_000L;
        PairPending.mark(Arrays.asList(spanned("dvr_d.mp4", start, start + 60_000L),
                spanned("dvr_e.mp4", start + 60_000L, start + 120_000L)), open, NOW);
        assertEquals(1, reads.get());
    }

    @Test
    public void onlyLoneDashcamClipsOfAGroupedPageAreMarked() throws Exception {
        long fresh = NOW - 60_000L;
        JSONObject owned = lone("dvr_a.mp4", fresh);
        owned.getJSONArray("partners").put(new JSONObject().put("id", "x"));
        JSONObject ungrouped = lone("dvr_b.mp4", fresh);
        ungrouped.remove("partners");
        JSONObject leader = lone("cam_c.mp4", fresh);
        JSONObject alone = lone("dvr_d.mp4", fresh);
        List<JSONObject> rows = new ArrayList<>(Arrays.asList(owned, ungrouped, leader, alone));
        PairPending.mark(rows, () -> NONE, NOW);
        assertEquals(Arrays.asList(false, false, false, true), marked(rows));
        assertTrue(alone.getBoolean("pairPending"));
        PairPending.mark(null, () -> NONE, NOW);
    }

    private static boolean pending(JSONObject row, List<RecordingSpanHints.Live> open) {
        PairPending.mark(Collections.singletonList(row), () -> open, NOW);
        return row.has("pairPending");
    }

    private static List<Boolean> marked(List<JSONObject> rows) {
        List<Boolean> out = new ArrayList<>();
        for (JSONObject row : rows) out.add(row.has("pairPending"));
        return out;
    }

    // A grouped row with no partners and no span.
    private static JSONObject lone(String name, long stamp) throws Exception {
        return new JSONObject().put("filename", name).put("timestamp", stamp)
                .put("partners", new JSONArray());
    }

    private static JSONObject spanned(String name, long start, long end) throws Exception {
        return lone(name, start).put("start", start).put("end", end);
    }

    private static List<RecordingSpanHints.Live> open(String name, long since) {
        return Collections.singletonList(
                new RecordingSpanHints.Live(name, RecordingSpanHints.typeOf(name), since));
    }
}
