package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.server.timeline.SidecarTimeline;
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

    private static String grid(int w, int h, String tiles) {
        return "{\"version\":3,\"grid\":{\"v\":1,\"frame\":{\"width\":" + w + ",\"height\":" + h + "},"
                + "\"tiles\":[" + tiles + "],\"aspect\":0.5625,"
                + "\"dashcam\":{\"split\":0.7,\"cells\":[\"left\",\"rear\",\"right\"]}}}";
    }

    private static final String STD = "\"front\",\"right\",\"rear\",\"left\"";

    @Test
    public void excerptRetainsTileOrderAndOnlyEncodesTheSelectedInterval() throws Exception {
        File a = mp4("cam_clip", grid(1920, 1080, STD));
        TimelineData.ClipRef source = clip(a, null, 90_000L, 200_000L);
        DashcamViewExportApi.Plan plan = DashcamViewExportApi.planExcerpt(
                source, source.fp(), 30_000L, 45_000L, "left");
        assertFalse(plan.copy);
        assertEquals("left", plan.camera);
        assertEquals(15_000L, plan.playMs);
        assertEquals(120_000L, plan.from);
        assertEquals(135_000L, plan.to);
        assertEquals(a, plan.leaders.get(0).file);
        assertEquals("left", plan.leaders.get(0).grid.roles[3]);
    }

    @Test
    public void pickedClipsAreJoinedBackToBack() throws Exception {
        File a = mp4("cam_a", grid(1920, 1080, STD));
        File b = mp4("cam_b", grid(1920, 1080, STD));
        long hours = 3L * 3_600_000L;
        DashcamViewExportApi.Plan p = DashcamViewExportApi.planIds(Arrays.asList(
                clip(b, null, hours, hours + 120_000L), clip(a, null, 0L, 120_000L)), "rear");
        assertFalse(p.copy);
        assertEquals("rear", p.camera);
        assertEquals(2, p.leaders.size());
        assertEquals(a, p.leaders.get(0).file);
        assertEquals(240_000L, p.playMs);
        // Sized from the 4 played minutes, not the 3-hour span between the clips.
        DashcamViewExportApi.Plan four = DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 240_000L)), "rear");
        assertEquals(DashcamViewExportApi.estimateBytes(four), DashcamViewExportApi.estimateBytes(p));
    }

    @Test
    public void sidecarTileOrderIsKept() throws Exception {
        File a = mp4("cam_g", grid(2560, 1440, "\"rear\",\"left\",\"front\",\"right\""));
        DashcamViewExportApi.Plan p = DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 60_000L)), "front");
        assertEquals(2560, p.leaders.get(0).grid.width);
        assertEquals("front", p.leaders.get(0).grid.roles[2]);
    }

    @Test
    public void onlyAGridBlockProvesTheTiles() throws Exception {
        File none = mp4("cam_n", null);
        File geo = mp4("cam_o", "{\"version\":3,\"geo\":{}}");
        File dash = mp4("cam_d", "{\"version\":3,\"layout\":\"dashcam\"}");
        File lens = mp4("cam_l", "{\"version\":3,\"lens\":{\"raw\":true}}");
        File tagged = mp4("cam_t", grid(1920, 1080, STD));
        for (TimelineData.ClipRef c : Arrays.asList(clip(none, null, 0L, 60_000L), clip(geo, null, 0L, 60_000L),
                clip(dash, null, 0L, 60_000L), clip(lens, null, 0L, 60_000L), clip(tagged, "dashcam", 0L, 60_000L))) {
            assertNull(c.absPath, DashcamViewExportApi.cameraGrid(c, new File(c.absPath)));
            assertRefused("no_tiles", c, null);
        }
    }

    @Test
    public void mixedSizesAreRefused() throws Exception {
        File a = mp4("cam_s", grid(1920, 1080, STD));
        File b = mp4("cam_u", grid(2560, 1440, STD));
        assertRefused("mixed_sizes", clip(a, null, 0L, 60_000L), clip(b, null, 60_000L, 120_000L));
    }

    @Test
    public void oneCameraIsCappedAtFifteenMinutes() throws Exception {
        File a = mp4("cam_x", grid(1920, 1080, STD));
        assertRefused("range_camera", clip(a, null, 0L, 16L * 60_000L), null);
        DashcamViewExportApi.Plan copy = DashcamViewExportApi.planIds(Arrays.asList(clip(a, null, 0L, 16L * 60_000L)));
        assertTrue(copy.copy);
    }

    @Test
    public void savedCameraIsNotIndexedAsWindshield() {
        SidecarTimeline.Facts f = new SidecarTimeline.Facts();
        f.layout = "camera";
        assertEquals("camera", SidecarTimeline.layoutFor("replay", "replay_20261215_120000.mp4", f));
    }

    private static void assertRefused(String code, TimelineData.ClipRef a, TimelineData.ClipRef b) {
        try {
            DashcamViewExportApi.planIds(b == null ? Arrays.asList(a) : Arrays.asList(a, b), "left");
            fail(code);
        } catch (DashcamViewExportApi.Refusal r) {
            assertEquals(code, r.code);
        }
    }
}
