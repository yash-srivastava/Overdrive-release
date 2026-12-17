package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class RangeCopySpliceTest {
    @Test
    public void clipsFollowEachOtherWithoutWallClockHoles() {
        RangeCopyExporter.Splice s = new RangeCopyExporter.Splice();
        s.beginClip(1_000_000L); // first sync frame 1 s into the clip
        assertEquals(0L, s.video(1_000_000L));
        assertEquals(66_667L, s.video(1_066_667L));
        assertEquals(133_334L, s.video(1_133_334L));
        s.endClip();
        // Next clip (minutes later on the wall clock) starts one frame after the last one.
        s.beginClip(0L);
        assertEquals(200_001L, s.video(0L));
        assertEquals(266_668L, s.video(66_667L));
    }

    @Test
    public void audioMapsWithoutChangingVideoTracking() {
        RangeCopyExporter.Splice s = new RangeCopyExporter.Splice();
        s.beginClip(0L);
        s.video(0L);
        s.video(50_000L);
        assertEquals(21_333L, s.map(21_333L));
        assertEquals(50_000L, s.lastIn());
        assertEquals(50_000L, s.frameUs());
        s.endClip();
        assertEquals(100_000L, s.cursor());
    }

    @Test
    public void emptyClipLeavesCursorAlone() {
        RangeCopyExporter.Splice s = new RangeCopyExporter.Splice();
        s.beginClip(0L);
        s.endClip();
        assertEquals(0L, s.cursor());
    }
}
