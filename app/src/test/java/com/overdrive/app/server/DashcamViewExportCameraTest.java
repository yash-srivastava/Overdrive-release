package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import com.overdrive.app.server.timeline.TimelineData;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DashcamViewExportCameraTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private TimelineData.ClipRef clip(File mp4, String layout, long start, long end) {
        return new TimelineData.ClipRef("id" + start, "normal", mp4.getAbsolutePath(), layout,
                start, end, 100L, 0L, true);
    }

    private File mp4(String name, String sidecar) throws Exception {
        File f = tmp.newFile(name + ".mp4");
        if (sidecar != null) {
            Files.write(new File(f.getParentFile(), name + ".json").toPath(), sidecar.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    @Test
    public void plainGridClipsGiveOneCameraPlan() throws Exception {
        File a = mp4("cam_a", "{\"version\":3,\"geo\":{}}");
        File b = mp4("cam_b", null);
        DashcamViewExportApi.Plan p = DashcamViewExportApi.planIds(Arrays.asList(
                clip(b, null, 120_000L, 240_000L), clip(a, null, 0L, 120_000L)), "rear");
        assertFalse(p.copy);
        assertEquals("rear", p.camera);
        assertEquals(2, p.leaders.size());
        assertEquals(a, p.leaders.get(0).file);
        assertNull(p.leaders.get(0).grid);
    }

    @Test
    public void sidecarTileOrderIsKept() throws Exception {
        File a = mp4("cam_g", "{\"version\":3,\"grid\":{\"v\":1,\"frame\":{\"width\":2560,\"height\":1440},"
                + "\"tiles\":[\"rear\",\"left\",\"front\",\"right\"],\"aspect\":0.5625,"
                + "\"dashcam\":{\"split\":0.7,\"cells\":[\"left\",\"rear\",\"right\"]}}}");
        DashcamViewExportApi.Plan p = DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 60_000L)), "front");
        assertEquals(2560, p.leaders.get(0).grid.width);
        assertEquals("front", p.leaders.get(0).grid.roles[2]);
    }

    @Test
    public void clipsWithoutKnownTilesAreRefused() throws Exception {
        File dash = mp4("cam_d", "{\"version\":3,\"layout\":\"dashcam\"}");
        File lens = mp4("cam_l", "{\"version\":3,\"lens\":{\"raw\":true}}");
        File plain = mp4("cam_p", null);
        for (TimelineData.ClipRef c : Arrays.asList(clip(dash, null, 0L, 60_000L), clip(lens, null, 0L, 60_000L),
                clip(plain, "dashcam", 0L, 60_000L))) {
            assertSame(c.absPath, DashcamViewExportApi.NOT_TILED,
                    DashcamViewExportApi.cameraGrid(c, new File(c.absPath)));
            try {
                DashcamViewExportApi.planIds(Arrays.asList(c), "left");
                fail(c.absPath);
            } catch (DashcamViewExportApi.Refusal r) {
                assertEquals("unavailable", r.code);
            }
        }
    }

    @Test
    public void oneCameraIsCappedAtFifteenMinutes() throws Exception {
        File a = mp4("cam_x", null);
        try {
            DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 16L * 60_000L)), "front");
            fail();
        } catch (DashcamViewExportApi.Refusal r) {
            assertEquals("range_camera", r.code);
        }
        DashcamViewExportApi.Plan grid = DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 16L * 60_000L)));
        assertEquals(1, grid.leaders.size());
    }
}
