package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The drainer blocks in dequeueOutputBuffer instead of polling with 10 ms
 * timeouts plus backoff sleeps. It may skip the sleep only after a real wait in
 * the codec; every pass that returns early keeps the backoff so it cannot spin.
 */
public class HardwareEventRecorderGpuDrainPacingTest {

    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java";

    private static final long T = HardwareEventRecorderGpu.DRAINER_DEQUEUE_TIMEOUT_US;

    @Test
    public void fullTimeoutWaitCountsAsCodecPacing() {
        assertTrue(HardwareEventRecorderGpu.drainPassWaitedInCodec(
                MediaCodec.INFO_TRY_AGAIN_LATER, T, T * 1000L));
    }

    @Test
    public void earlyTryAgainOrNonBlockingDequeueKeepsTheBackoff() {
        assertFalse(HardwareEventRecorderGpu.drainPassWaitedInCodec(
                MediaCodec.INFO_TRY_AGAIN_LATER, T, 1_000_000L));
        assertFalse(HardwareEventRecorderGpu.drainPassWaitedInCodec(
                MediaCodec.INFO_TRY_AGAIN_LATER, 0L, 10_000_000_000L));
        assertFalse(HardwareEventRecorderGpu.drainPassWaitedInCodec(
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, T, T * 1000L));
    }

    @Test
    public void waitIsBoundedForStopLatencyAndCloseDrainStaysShort() throws Exception {
        // Native dequeue is not interruptible: the timeout bounds how long the
        // 2 s teardown joins wait for an idle drainer.
        assertTrue(T >= 50_000L && T <= 100_000L);
        assertTrue(HardwareEventRecorderGpu.SYNC_DRAIN_DEQUEUE_TIMEOUT_US <= 10_000L);

        String source = read(RECORDER);
        int loop = source.indexOf("}, \"GpuEncoderDrainer\");");
        int loopStart = source.lastIndexOf("while (drainerRunning) {", loop);
        assertTrue(loopStart > 0);
        String body = source.substring(loopStart, loop);
        assertTrue(body.contains("drainEncoderInternal(DRAINER_DEQUEUE_TIMEOUT_US)"));
        // Sleep skipped only for frames or a real codec wait; backoff otherwise.
        int waited = body.indexOf("} else if (lastDrainPassWaitedInCodec) {");
        int backoff = body.indexOf("Thread.sleep(emptyDrainSleepMs);");
        assertTrue(waited > 0 && backoff > waited);

        // Close-path final drain keeps the short wait via the no-arg overload.
        assertTrue(source.contains(
                "return drainEncoderInternal(SYNC_DRAIN_DEQUEUE_TIMEOUT_US);"));
        // Every pass starts with the flag cleared, before any early return.
        int pass = source.indexOf("private int drainEncoderInternal(long firstDequeueTimeoutUs) {");
        int clear = source.indexOf("lastDrainPassWaitedInCodec = false;", pass);
        int firstReturn = source.indexOf("return 0;", pass);
        assertTrue(pass > 0 && clear > pass && clear < firstReturn);
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
