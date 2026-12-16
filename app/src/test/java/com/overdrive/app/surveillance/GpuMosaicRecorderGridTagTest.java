package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class GpuMosaicRecorderGridTagTest {

    @Test
    public void dilink5PassthroughIsTaggedAsTheGrid() throws Exception {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        r.setCameraLayout(1);
        assertFalse("other full-frame passthroughs stay untagged", r.recordsGrid());
        r.setPassthroughGrid(true);
        assertTrue(r.recordsGrid());
        // The passthrough branch ignores the dashcam composition.
        r.setRecordingLayout(1);
        assertTrue(r.recordsGrid());
        JSONObject grid = LensTag.buildGrid(r, Long.MIN_VALUE);
        assertNotNull(grid);
        assertEquals("[\"front\",\"right\",\"rear\",\"left\"]", grid.getJSONArray("tiles").toString());
    }

    @Test
    public void gridMustPredateTheClip() {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        r.setCameraLayout(1);
        long before = System.currentTimeMillis() - 1_000L;
        r.setPassthroughGrid(true);
        assertNull("a clip that started before the change is not tagged", LensTag.buildGrid(r, before));
        assertNotNull(LensTag.buildGrid(r, System.currentTimeMillis() + 1_000L));
    }

    @Test
    public void otherLayoutsAreUnchanged() {
        GpuMosaicRecorder r = new GpuMosaicRecorder();
        r.setPassthroughGrid(true);
        assertTrue(r.recordsGrid());
        r.setRecordingLayout(1);
        assertFalse(r.recordsGrid());
        r.setRecordingLayout(0);
        r.setCameraLayout(3);
        assertFalse(r.recordsGrid());
    }
}
