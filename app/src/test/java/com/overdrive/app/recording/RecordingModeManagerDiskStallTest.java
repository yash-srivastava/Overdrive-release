package com.overdrive.app.recording;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class RecordingModeManagerDiskStallTest {

    @Test
    public void eventOnlyRecordingProbesItsStorageWithoutRestartingProximityMode() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        int diskStalled = source.indexOf("boolean diskStalled = modeActive");
        int probe = source.indexOf("reportDiskWriteFaultAsync();", diskStalled);
        int wedge = source.indexOf("boolean wedgeSymptoms = modeActive", diskStalled);

        assertTrue(diskStalled >= 0);
        assertTrue(probe > diskStalled && probe < wedge);
        assertFalse(source.substring(diskStalled, source.indexOf(';', diskStalled))
                .contains("currentMode != Mode.PROXIMITY_GUARD"));
        assertTrue(source.substring(wedge, source.indexOf(';', wedge))
                .contains("currentMode != Mode.PROXIMITY_GUARD"));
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
