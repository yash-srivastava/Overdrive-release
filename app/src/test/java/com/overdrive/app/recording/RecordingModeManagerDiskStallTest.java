package com.overdrive.app.recording;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class RecordingModeManagerDiskStallTest {

    @Test
    public void anOpenClipWithoutSamplesIsStalled() {
        assertTrue(RecordingModeManager.isOutputStalled(true, false, false, 8_001L));
        assertFalse(RecordingModeManager.isOutputStalled(true, false, false, 8_000L));
        assertFalse("no clip open", RecordingModeManager.isOutputStalled(false, false, false, 60_000L));
        assertFalse("camera paused", RecordingModeManager.isOutputStalled(true, true, false, 60_000L));
        assertFalse("segment just rotated", RecordingModeManager.isOutputStalled(true, false, true, 60_000L));
        assertFalse("nothing written yet", RecordingModeManager.isOutputStalled(true, false, false, -1L));
    }

    @Test
    public void theStorageCheckNeedsNoActiveModeButTheRestartDoes() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        int stalled = source.indexOf("boolean outputStalled = isOutputStalled(");
        int disk = source.indexOf("boolean diskStalled = modeActive", stalled);
        int check = source.indexOf("if (outputStalled) {", disk);
        int probe = source.indexOf("reportDiskWriteFaultAsync();", check);
        int wedge = source.indexOf("boolean wedgeSymptoms = modeActive", probe);

        assertTrue(stalled >= 0 && disk > stalled && check > disk && probe > check && wedge > probe);
        assertFalse(source.substring(stalled, disk).contains("modeActive"));
        assertTrue(source.substring(disk, check).contains("currentMode != Mode.PROXIMITY_GUARD"));
    }

    @Test
    public void storageProbeUsesTheActiveMuxerDirectoryAndIsSingleFlight() throws Exception {
        String manager = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        int start = manager.indexOf("private void reportDiskWriteFaultAsync()");
        int end = manager.indexOf("private static final long DISK_WRITE_STALL_THRESHOLD_MS", start);
        String probe = manager.substring(start, end);

        assertTrue(probe.contains("pipeline.getCurrentOutputPath()"));
        assertTrue(probe.contains("diskWriteFaultProbeInFlight.compareAndSet(false, true)"));
        assertTrue(probe.contains("reportWriteFault(dir)"));
        assertTrue(probe.contains("diskWriteFaultProbeInFlight.set(false)"));

        String pipeline = read("app/src/main/java/com/overdrive/app/surveillance/GpuSurveillancePipeline.java");
        assertTrue(pipeline.contains("return enc != null ? enc.getCurrentOutputPath() : null;"));
        String encoder = read("app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java");
        assertTrue(encoder.contains("private volatile String outputPath;"));
    }

    private static String read(String path) throws Exception {
        Path file = Paths.get(path);
        if (!Files.exists(file)) file = Paths.get("..").resolve(path);
        return new String(Files.readAllBytes(file), "UTF-8");
    }
}
