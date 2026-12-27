package com.overdrive.app.camera.rearview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class ReverseRearViewConfigTest {
    @Test
    public void offTopRightAndAQuarterWideUnlessSaved() throws Exception {
        for (JSONObject o : new JSONObject[]{null, new JSONObject(), new JSONObject().put("corner", "bl").put("sizePct", "x")}) {
            ReverseRearViewConfig c = ReverseRearViewConfig.parse(o);
            assertFalse(c.enabled);
            assertFalse(c.left);
            assertEquals(25, c.sizePct);
        }
        ReverseRearViewConfig c = ReverseRearViewConfig.parse(
                new JSONObject().put("enabled", true).put("sizePct", 90).put("corner", "tl"));
        assertTrue(c.enabled);
        assertTrue(c.left);
        assertEquals(40, c.sizePct);
        assertEquals(15, ReverseRearViewConfig.parse(new JSONObject().put("sizePct", 1)).sizePct);
    }

    @Test
    public void itStaysInATopCornerAndTheTopHalf() {
        assertArrayEquals(new int[]{1416, 24, 480, 360}, new ReverseRearViewConfig(true, 25, false).rect(1920, 1080));
        assertArrayEquals(new int[]{24, 24, 480, 360}, new ReverseRearViewConfig(true, 25, true).rect(1920, 1080));
        assertArrayEquals("as large in portrait", new int[]{576, 24, 480, 360},
                new ReverseRearViewConfig(true, 25, false).rect(1080, 1920));
        for (int size : new int[]{15, 20, 25, 35, 40}) {
            for (int[] s : new int[][]{{1920, 1080}, {1080, 1920}, {1280, 720}, {1920, 720}}) {
                int[] r = new ReverseRearViewConfig(true, size, false).rect(s[0], s[1]);
                assertTrue(r[0] >= 24 && r[0] + r[2] == s[0] - 24);
                assertTrue(r[1] + r[3] <= s[1] / 2);
                assertEquals(4f / 3f, r[2] / (float) r[3], 0.02f);
            }
        }
    }

    /** Its layer draws on the camera's GL context: gone before the camera's stop ends that context. */
    @Test
    public void thePipelineReleasesItBeforeTheCamera() throws Exception {
        File root = new File("").getAbsoluteFile();
        while (!new File(root, "app/src/main").isDirectory()) root = root.getParentFile();
        String s = new String(Files.readAllBytes(new File(root,
                "app/src/main/java/com/overdrive/app/surveillance/GpuSurveillancePipeline.java").toPath()), StandardCharsets.UTF_8);
        int stop = s.indexOf("    public void stop() {");
        int release = s.indexOf("ReverseRearView.onPipelineStopping()", stop);
        int camera = s.indexOf("cameraStopClean = camera.stop();", stop);
        assertTrue(stop > 0 && release > stop && camera > release);
    }
}
