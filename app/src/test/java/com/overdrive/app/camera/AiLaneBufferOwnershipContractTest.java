package com.overdrive.app.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** Keeps reusable GPU readback arrays single-owner while the asynchronous AI worker reads them. */
public class AiLaneBufferOwnershipContractTest {

    @Test
    public void readbackWaitsForWorkerAndWorkerReleasesItsBusyGate() throws IOException {
        String lane = read("app/src/main/java/com/overdrive/app/camera/AiLaneGl.java");
        String worker = read("app/src/main/java/com/overdrive/app/camera/AiLaneWorker.java");
        String downscaler = read("app/src/main/java/com/overdrive/app/surveillance/GpuDownscaler.java");
        String sentry = read("app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java");

        int idleGate = lane.indexOf("&& !aiLaneWorker.isBusy()");
        int readback = lane.indexOf("frameForWorker = downscaler.readPixelsDirect(textureId);");
        assertTrue("AI readback must be gated while the previous frame is in use",
                idleGate >= 0 && readback > idleGate);

        int acquire = worker.indexOf("busy.compareAndSet(false, true)");
        int submit = worker.indexOf("executor.execute(task)");
        int release = worker.indexOf("finally {\n                busy.set(false);");
        assertTrue("Worker must claim the frame before queueing it", acquire >= 0 && submit > acquire);
        assertTrue("The task must release the gate in its finally block",
                release > acquire && submit > release);
        assertFalse(worker.contains("FrameRecycler"));
        assertFalse(worker.contains("inFlightFrames"));

        assertTrue(downscaler.contains("private DirectRgbReadback directReadback;"));
        assertFalse(downscaler.contains("recycleBuffer(byte[] buffer)"));
        assertFalse(sentry.contains("recycleBuffer("));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
