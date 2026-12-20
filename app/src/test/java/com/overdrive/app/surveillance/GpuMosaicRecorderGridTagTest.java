package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class GpuMosaicRecorderGridTagTest {

    private static long now() {
        return System.currentTimeMillis();
    }

    /** As GpuSurveillancePipeline sets up a fresh DiLink 5 recorder. */
    private static GpuMosaicRecorder dilink5() {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        r.setPassthroughGrid(true);
        r.setCameraLayout(1);
        return r;
    }

    @Test
    public void freshDilink5RecorderTagsItsFirstClip() throws Exception {
        GpuMosaicRecorder r = dilink5();
        assertTrue(r.recordsGrid());
        // A clip that started a moment ago: tagged through recordsGrid() and the pre-roll check.
        JSONObject grid = LensTag.buildGrid(r, now() - 5_000L);
        assertNotNull(grid);
        assertEquals("[\"front\",\"right\",\"rear\",\"left\"]", grid.getJSONArray("tiles").toString());
    }

    @Test
    public void driveSentrySwitchKeepsThePassthroughTagged() {
        GpuMosaicRecorder r = dilink5();
        r.setRecordingLayout(1);
        r.setRecordingLayout(0);
        assertNotNull(LensTag.buildGrid(r, now() - 5_000L));
    }

    @Test
    public void otherPassthroughsAreNotTagged() {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        r.setPassthroughGrid(false);
        r.setCameraLayout(1);
        assertFalse(r.recordsGrid());
        assertNull(LensTag.buildGrid(r, now() + 120_000L));
    }

    @Test
    public void realSwitchesStillRestartThePreRoll() {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        long before = now() - 1_000L;
        r.setRecordingLayout(1);
        assertNull(LensTag.buildGrid(r, now() + 120_000L));
        r.setRecordingLayout(0);
        assertNull("grid since just now: an earlier clip is not tagged", LensTag.buildGrid(r, before));
        assertNotNull(LensTag.buildGrid(r, now() + 120_000L));
        r.setCameraLayout(3);
        assertFalse(r.recordsGrid());
    }
}
