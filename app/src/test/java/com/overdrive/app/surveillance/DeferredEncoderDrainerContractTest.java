package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The pipeline's own encoder is built at daemon boot whatever the mode, but nothing
 * can feed it before start(). Its drainer (which also starts the disk writer) must
 * wait for start() instead of polling an idle codec, e.g. after a restart with ACC
 * OFF that resolves to NONE. Every other encoder keeps starting its drainer in init().
 */
public class DeferredEncoderDrainerContractTest {

    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java";
    private static final String PIPELINE =
            "app/src/main/java/com/overdrive/app/surveillance/GpuSurveillancePipeline.java";

    @Test
    public void initStartsTheDrainerUnlessDeferred() throws Exception {
        String src = read(RECORDER);
        int init = src.indexOf("SOTA: Start background drainer thread");
        assertTrue(init > 0);
        String gate = src.substring(init, src.indexOf("cpuInputOpen = cpuFrames;", init));
        assertTrue(gate.contains("if (deferDrainerStart) {"));
        assertTrue(gate.contains("} else {\n            startDrainerThread();"));
        assertTrue(src.contains("private volatile boolean deferDrainerStart = false;"));
    }

    @Test
    public void deferredStartNeverRevivesAReleasedEncoder() throws Exception {
        String src = read(RECORDER);
        int m = src.indexOf("public void startDeferredDrainer() {");
        assertTrue(m > 0);
        String body = src.substring(m, src.indexOf("\n    }\n", m));
        // One-shot, then the normal guarded start: release() and camera-close
        // latches inside startDrainerThread() still apply.
        assertTrue(body.contains("if (!deferDrainerStart) return;"));
        assertTrue(body.contains("deferDrainerStart = false;"));
        assertTrue(body.contains("startDrainerThread();"));
        assertFalse(body.contains("drainerRestartSuppressed"));
        assertFalse(body.contains("drainerSuppressedForCameraClose"));
    }

    @Test
    public void pipelineDefersAtInitAndStartsBeforeTheCamera() throws Exception {
        String src = read(PIPELINE);
        int initLocked = src.indexOf("encoder.setDeferDrainerStart(true);");
        assertTrue(initLocked > 0);
        assertTrue(src.indexOf("encoder.init();", initLocked) - initLocked < 200);
        // Only the boot/start encoder defers; reinitializeEncoder keeps starting at once.
        assertTrue(count(src, "setDeferDrainerStart(true)") == 1);

        int start = src.indexOf("// Reinitialize if stopped (encoder/recorder were released)");
        assertTrue(start > 0);
        int deferred = src.indexOf("startEncoder.startDeferredDrainer();", start);
        int camera = src.indexOf("camera.start(startEpoch);", start);
        assertTrue(deferred > start && camera > deferred);
        assertTrue(src.indexOf("init();", start) < deferred);
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
