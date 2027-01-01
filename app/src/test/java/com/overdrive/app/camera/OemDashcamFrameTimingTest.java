package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** OEM dashcam frame timing (#1786): ms HAL stamps and follow-mode pacing. */
public class OemDashcamFrameTimingTest {

    private static final long MS = 1_000_000L;

    @Test
    public void millisecondHalStampsMapToNanoTimeWithoutAJump() {
        CaptureClock clock = new CaptureClock();
        // D50F log: stamp 85285707 (ms since boot) picked up ~61 ms later.
        long rawMs = 85_285_707L;
        long pickup = rawMs * MS + 61 * MS;
        long first = clock.frameTimeNs(rawMs, pickup);
        assertEquals(CaptureClock.ON, clock.state());
        assertEquals(MS, clock.unitNs());
        assertEquals(rawMs * MS, first);
        long prev = first;
        for (int i = 1; i <= 60; i++) {
            long raw = rawMs + i * 33L;
            long t = clock.frameTimeNs(raw, raw * MS + 61 * MS);
            assertEquals(raw * MS, t);
            long gap = t - prev;
            assertTrue("no clock-domain jump", gap > 0 && gap < 100 * MS);
            prev = t;
        }
    }

    @Test
    public void stuckHalStampsFallBackToPickupTime() {
        CaptureClock clock = new CaptureClock();
        long base = 5_000_000_000L;
        for (int i = 0; i < 40; i++) {
            long pickup = base + i * 33 * MS;
            assertEquals(pickup, clock.frameTimeNs(1234L, pickup));
        }
        assertEquals(CaptureClock.OFF, clock.state());
    }

    @Test
    public void followPacerHalvesA30FpsFeedTo15() {
        RecorderFramePacer pacer = new RecorderFramePacer();
        int admitted = 0;
        for (int i = 0; i < 300; i++) {  // 10 s at 30 fps
            if (pacer.admit(1_000 * MS + i * 33_333_333L, 15)) admitted++;
        }
        assertTrue("about 15 fps, got " + admitted, admitted >= 145 && admitted <= 155);
    }

    @Test
    public void followPacerKeepsEveryFrameWhenTheLoopAlreadyCoalescedTo15() {
        // GL loop under pano load only latches every other camera frame. The old
        // iteration stride halved these again (~7.5 fps); time pacing keeps them.
        RecorderFramePacer pacer = new RecorderFramePacer();
        int admitted = 0;
        for (int i = 0; i < 150; i++) {
            if (pacer.admit(1_000 * MS + i * 66_666_666L, 15)) admitted++;
        }
        assertEquals(150, admitted);
    }

    @Test
    public void followPacerHolds15AtAnUnevenCoalescedRate() {
        // ~20 fps of latched frames (some merged) still yields about 15 fps.
        RecorderFramePacer pacer = new RecorderFramePacer();
        int admitted = 0;
        for (int i = 0; i < 200; i++) {
            if (pacer.admit(1_000 * MS + i * 50 * MS, 15)) admitted++;
        }
        assertTrue("about 15 fps, got " + admitted, admitted >= 140 && admitted <= 160);
    }

    @Test
    public void fixedRatesBelowTheHalFloorUseEvenFrameStride() {
        for (int target : new int[]{1, 3, 7, 10, 14}) {
            int hal = OemDashcamPipeline.fixedHalFps(target);
            assertTrue("HAL rate stays in supported range", hal >= 15 && hal <= 60);
            assertEquals("requested output rate", target,
                    OemDashcamPipeline.followEncodeFps(hal, target));
        }
        assertEquals(22, OemDashcamPipeline.fixedHalFps(22));
        assertEquals(60, OemDashcamPipeline.fixedHalFps(60));
    }

    @Test
    public void followHalFpsKeepsItsSelectionAndFixedHalSupportsLowTargets() {
        assertEquals(22, OemDashcamPipeline.followHalFps(22, 30, 22));
        assertEquals(15, OemDashcamPipeline.followHalFps(3, 30, 3));
        assertEquals(15, OemDashcamPipeline.followHalFps(7, 30, 7));
        assertEquals(15, OemDashcamPipeline.followHalFps(4, 30, 4));
        assertEquals(15, OemDashcamPipeline.followHalFps(8, 30, 8));
        assertEquals(21, OemDashcamPipeline.fixedHalFps(7));
        assertEquals(7, OemDashcamPipeline.followEncodeFps(21, 7));
    }

    @Test
    public void fixedModeKeepsParkedSentryAtFifteenWhenItsTargetIsTen() throws IOException {
        int parkedHal = OemDashcamPipeline.clampHalFps(10);
        int parkedStrideTarget = OemDashcamPipeline.fixedModeStrideTarget(true, 10);
        assertEquals(15, parkedHal);
        assertEquals(0, parkedStrideTarget);
        assertEquals(1, OemDashcamPipeline.followDrawStride(parkedHal, parkedStrideTarget));
        assertEquals(15, OemDashcamPipeline.followEncodeFps(parkedHal, parkedStrideTarget));

        int driveStrideTarget = OemDashcamPipeline.fixedModeStrideTarget(false, 10);
        int driveHal = OemDashcamPipeline.fixedHalFps(driveStrideTarget);
        assertEquals(10, driveStrideTarget);
        assertEquals(10, OemDashcamPipeline.followEncodeFps(driveHal, driveStrideTarget));

        String source = read("app/src/main/java/com/overdrive/app/camera/OemDashcamPipeline.java");
        assertTrue(source.contains("sessionFollowParkedFps = fixedModeStrideTarget(true, parkedFps);"));
        assertTrue(source.contains("if (axisFollow > 0) fps = fixedHalFps(axisFollow);"));
    }

    @Test
    public void fixedLowDriveRateRestoresEncoderRateOnParkedAxis() throws IOException {
        int driveHal = OemDashcamPipeline.fixedHalFps(3);
        int driveEncode = OemDashcamPipeline.followEncodeFps(driveHal, 3);
        int parkedHal = OemDashcamPipeline.clampHalFps(10);
        int parkedTarget = OemDashcamPipeline.fixedModeStrideTarget(true, 3);
        int parkedEncode = OemDashcamPipeline.followEncodeFps(parkedHal, parkedTarget);

        assertEquals(3, driveEncode);
        assertEquals(0, parkedTarget);
        assertEquals(15, parkedEncode);

        String source = read("app/src/main/java/com/overdrive/app/camera/OemDashcamPipeline.java");
        assertTrue(source.contains("oldEncodeFps = encodeFps();"));
        assertTrue(source.contains("newEncodeFps = encodeFps();"));
        assertTrue(source.contains("if (enc != null && newEncodeFps != oldEncodeFps)"));
        assertTrue(source.contains("enc.setTargetFps(newEncodeFps);"));
    }

    @Test
    public void pipelineUsesCaptureClockAndTimePacing() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/camera/OemDashcamPipeline.java");
        assertTrue(src.contains("captureClock.frameTimeNs(halTs, System.nanoTime())"));
        assertTrue(src.contains("if (admitRecorderFrame(stride, clipDrawStride, ptsNs))"));
        assertTrue(src.contains("followPacer.admit(ptsNs, encodeFps())"));
        assertFalse("no raw-HAL seed / nanoTime latch",
                src.contains("useSystemNanoForPts") || src.contains("firstHalPtsNs"));
    }

    private static String read(String rel) throws IOException {
        Path p = Paths.get(rel);
        if (!Files.exists(p)) p = Paths.get("..").resolve(rel);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
