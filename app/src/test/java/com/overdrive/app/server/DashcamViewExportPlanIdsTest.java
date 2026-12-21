package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import com.overdrive.app.server.timeline.TimelineData;

import java.util.Arrays;

import org.junit.Test;

public class DashcamViewExportPlanIdsTest {
    private static TimelineData.ClipRef clip(String type, long start, long end, long bytes) {
        return new TimelineData.ClipRef("id" + start, type, "/sd/cam_" + start + ".mp4", null,
                start, end, bytes, 0L, true);
    }

    @Test
    public void excerptIsRelativeToOneExactClipAndChargesOnlyItsShare() throws Exception {
        TimelineData.ClipRef source = clip("sentry", 120_000L, 180_000L, 240_000L);
        DashcamViewExportApi.Plan plan = DashcamViewExportApi.planExcerpt(
                source, source.fp(), 5_000L, 20_000L, null);
        assertTrue(plan.copy);
        assertEquals(1, plan.leaders.size());
        assertEquals(120_000L, plan.leaders.get(0).clipStartWall);
        assertEquals(125_000L, plan.leaders.get(0).fromWall);
        assertEquals(140_000L, plan.leaders.get(0).toWall);
        assertEquals(60_000L, plan.bytes);
    }

    @Test
    public void refusesReplacementsAndInvalidExcerptBounds() {
        TimelineData.ClipRef source = clip("normal", 0, 60_000, 240_000);
        assertThrows(DashcamViewExportApi.Refusal.class, () ->
                DashcamViewExportApi.planExcerpt(source, "stale", 0, 5000, null));
        for (long[] range : new long[][]{{-1, 2000}, {0, 999}, {0, 60001}, {5000, 4000}, {1, Long.MIN_VALUE}}) {
            assertThrows(DashcamViewExportApi.Refusal.class, () ->
                    DashcamViewExportApi.planExcerpt(source, source.fp(), range[0], range[1], null));
        }
    }

    @Test
    public void pickedClipsAreJoinedInTimeOrderAndOverlapsTrimmed() throws Exception {
        DashcamViewExportApi.Plan p = DashcamViewExportApi.planIds(Arrays.asList(
                clip("normal", 120_000L, 240_000L, 90L),
                clip("normal", 0L, 120_000L, 90L),
                clip("sentry", 200_000L, 260_000L, 60L)));
        assertTrue(p.copy);
        assertEquals(3, p.leaders.size());
        assertEquals(0L, p.from);
        assertEquals(260_000L, p.to);
        assertEquals(0L, p.leaders.get(0).fromWall);
        assertEquals(120_000L, p.leaders.get(1).fromWall);
        // The sentry clip overlaps the previous one by 40 s: only its last 20 s are added.
        assertEquals(240_000L, p.leaders.get(2).fromWall);
        assertEquals(90L + 90L + 20L, p.bytes);
    }

    @Test
    public void windshieldClipsAndOverlongPicksAreRefused() {
        try {
            DashcamViewExportApi.planIds(Arrays.asList(clip("oemDashcam", 0L, 60_000L, 1L)));
            fail();
        } catch (DashcamViewExportApi.Refusal r) {
            assertEquals("unavailable", r.code);
        }
        try {
            DashcamViewExportApi.planIds(Arrays.asList(clip("normal", 0L, 61L * 60_000L, 1L)));
            fail();
        } catch (DashcamViewExportApi.Refusal r) {
            assertEquals("range_grid", r.code);
        }
    }

    @Test
    public void joinsOverOneFileAreRefused() {
        long twoGiB = 2L * 1024L * 1024L * 1024L;
        try {
            DashcamViewExportApi.planIds(Arrays.asList(clip("normal", 0L, 120_000L, twoGiB),
                    clip("normal", 120_000L, 240_000L, twoGiB)));
            fail();
        } catch (DashcamViewExportApi.Refusal r) {
            assertEquals("size_grid", r.code);
        }
    }
}
