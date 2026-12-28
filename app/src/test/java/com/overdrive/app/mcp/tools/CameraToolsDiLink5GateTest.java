package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Source-level guards for DiLink 5 stills: the agent reads RecordingModeManager's consumer verdict, checks it again
 * right before sampling, and never wakes, reopens or holds the camera source itself.
 */
public class CameraToolsDiLink5GateTest {

    private static final String RMM = "app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java";
    private static final String LIVE = "app/src/main/java/com/overdrive/app/mcp/tools/CameraLive.java";
    private static final String CAMERA = "app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java";

    @Test
    public void theCameraExposesItsConstructionTimeDiLink5Path() throws Exception {
        String camera = read(CAMERA);
        assertTrue(camera.contains("public boolean isDiLink5QCarCamPath() { return USE_DILINK5_QCARCAM_PATH; }"));
        assertTrue(camera.contains("private final boolean USE_DILINK5_QCARCAM_PATH ="));
    }

    @Test
    public void recordingModeManagerRecordsTheConsumerVerdictOnBothBranches() throws Exception {
        String rmm = read(RMM);
        assertTrue(rmm.contains("private volatile boolean diLink5ConsumerHeld = false;"));
        assertTrue(rmm.contains("public boolean isDiLink5CameraConsumerHeld()"));
        String reconcile = between(rmm, "private void reconcileDiLink5IdleSource(CameraIntent want)",
                "private void reconcileCameraProfileLocked()");
        assertOrdered(reconcile,
                "if (!diLink5CameraEnabled()) return;",
                "diLink5ConsumerHeld = true;",
                "pipeline.resumeIdleCameraSource(want.why);",
                "return;",
                "diLink5ConsumerHeld = false;",
                "pipeline.releaseIdleCameraSource(");
    }

    @Test
    public void theToolChecksAConsumerRightBeforeSamplingAndNeverDrivesTheSource() throws Exception {
        String live = read(LIVE);
        assertTrue(live.contains("rmm.isDiLink5CameraConsumerHeld()"));
        String sample = between(live, "private static McpToolResult sample(String camera, boolean woke)",
                "private static McpToolResult capture(");
        assertOrdered(sample,
                "CameraPolicy.Facts now = look();",
                "if (now.restarting) return restartBusy(camera);",
                "if (cam.isDiLink5QCarCamPath() && !CameraPolicy.diLink5ConsumerHolds(now)) {",
                "return withoutHolder(camera, CameraPolicy.diLink5WithoutHolder(now), woke);",
                "return capture(");
        // The process's mode counts even when a stopped pipeline still holds an older camera instance.
        assertTrue(live.contains("f.diLink5 = DiLink5Platform.isSelected()"
                + " || (cam != null && cam.isDiLink5QCarCamPath());"));
        assertFalse(live.contains("resumeIdleCameraSource"));
        assertFalse(live.contains("releaseIdleCameraSource"));
        assertFalse(live.contains("ForAgent"));
        assertFalse(live.contains("AgentStill"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new IOException("Could not locate " + relativePath);
    }

    private static String between(String source, String start, String end) {
        int startAt = source.indexOf(start);
        assertTrue("missing start marker: " + start, startAt >= 0);
        int endAt = source.indexOf(end, startAt + start.length());
        assertTrue("missing end marker: " + end, endAt > startAt);
        return source.substring(startAt, endAt);
    }

    private static void assertOrdered(String source, String... needles) {
        int cursor = -1;
        for (String needle : needles) {
            int at = source.indexOf(needle, cursor + 1);
            assertTrue("missing or out of order: " + needle, at > cursor);
            cursor = at;
        }
    }
}
