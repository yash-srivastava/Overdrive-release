package com.overdrive.app.audio;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The cabin-audio AAC encoder runs in async mode: its callbacks on the
 * "AudioDrain" HandlerThread ship each frame, and the capture thread takes free
 * input indices from a queue, instead of two threads polling dequeue*Buffer.
 * Stop still sends EOS and waits for it on progress (like the old drain loop),
 * and the teardown order (AudioRecord.stop, EOS, capture join, AudioRecord.release,
 * codec on its callback thread, thread) holds.
 */
public class AppAudioAsyncEncoderContractTest {

    private static final String SRC =
            "app/src/main/java/com/overdrive/app/audio/AppAudioCaptureController.java";

    @Test
    public void encoderIsAsyncWithItsOwnCallbackThread() throws Exception {
        String init = body(read(SRC), "private void initEncoder() throws IOException {");
        int thread = init.indexOf("encoderThread = new HandlerThread(\"AudioDrain\"");
        int callback = init.indexOf("aacEncoder.setCallback(");
        int configure = init.indexOf("aacEncoder.configure(");
        int start = init.indexOf("aacEncoder.start();");
        assertTrue(thread >= 0 && callback > thread);
        // Async mode has to be chosen before configure().
        assertTrue(configure > callback && start > configure);
        assertTrue(init.contains("freeInputs.offer(index);"));
        assertTrue(init.contains("onEncodedFrame(codec, index, info);"));
        assertTrue(init.contains("new Handler(encoderThread.getLooper())"));
    }

    @Test
    public void nothingPollsTheEncoderAnyMore() throws Exception {
        String src = read(SRC);
        assertFalse(src.contains("dequeueOutputBuffer("));
        assertFalse(src.contains("dequeueInputBuffer("));
        assertFalse(src.contains("private void drainLoop()"));
        String capture = body(src, "private void captureLoop() {");
        assertTrue(capture.contains("freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS)"));
        assertTrue(capture.contains("catch (InterruptedException ie)"));
    }

    @Test
    public void everyOutputBufferGoesBackToTheEncoder() throws Exception {
        String frame = body(read(SRC),
                "private void onEncodedFrame(MediaCodec codec, int index, MediaCodec.BufferInfo info) {");
        // Normal path, CSD/empty path and the closed-socket path release; both
        // failure catches release quietly and stop further sends.
        assertTrue(count(frame, "codec.releaseOutputBuffer(index, false);") >= 3);
        assertTrue(count(frame, "releaseQuietly(codec, index);") == 2);
        assertTrue(count(frame, "drainFailed = true;") == 2);
        // EOS is signalled whatever happened to the frame.
        int fin = frame.indexOf("} finally {");
        assertTrue(fin > 0 && frame.indexOf("latch.countDown()", fin) > fin);
        // The sample-clock PTS and the single wire write are unchanged.
        assertTrue(frame.contains("emittedSamples += AAC_SAMPLES_PER_FRAME;"));
        assertTrue(frame.contains("o.write(drainScratch, 0, frameBytes);"));
    }

    @Test
    public void cleanupSendsEosWaitsOnProgressThenTearsDownInOrder() throws Exception {
        String src = read(SRC);
        String cleanup = body(src, "private void cleanup() {");
        int recordStop = cleanup.indexOf("audioRecord.stop();");
        int eosQueue = cleanup.indexOf("MediaCodec.BUFFER_FLAG_END_OF_STREAM");
        // The tail wait also runs when no EOS could be queued; without an EOS the
        // socket output is shut so no write stays blocked through the joins.
        int eosWait = cleanup.indexOf("if (eos == null || !awaitDrainTail(eos)) {");
        assertTrue(cleanup.indexOf("shutdownIngestOutput();", eosWait) > eosWait);
        assertTrue(cleanup.contains("if (enc != null && encoderStarted) {"));
        // The capture thread is told to stop right after AudioRecord.stop(); its join
        // shares one 500 ms window with the drain tail, like the old executor.
        int captureStop = cleanup.indexOf("if (ex != null) ex.shutdownNow();");
        int join = cleanup.indexOf("ex.awaitTermination(Math.max(0L, joinDeadline - System.nanoTime()),");
        assertTrue(captureStop > cleanup.indexOf("audioRecord.stop();") && captureStop < cleanup.indexOf("MediaCodec.BUFFER_FLAG_END_OF_STREAM"));
        assertTrue(cleanup.contains("final long joinDeadline = System.nanoTime() + 500_000_000L;"));
        // An interrupted caller cannot cut the teardown short.
        int cleared = cleanup.indexOf("boolean wasInterrupted = Thread.interrupted();");
        assertTrue(cleared >= 0 && cleared < cleanup.indexOf("audioRecord.stop();"));
        assertTrue(cleanup.lastIndexOf("if (wasInterrupted) Thread.currentThread().interrupt();")
                > cleanup.indexOf("s.close();"));
        int recordRelease = cleanup.indexOf("audioRecord.release();");
        // stop()+release() run on the callback looper, so no callback overlaps them.
        int posted = cleanup.indexOf("new Handler(looper).post(");
        int fallback = cleanup.indexOf("if (!done) stopAndRelease(codec, released);");
        int quit = cleanup.indexOf("cb.quitSafely();");
        assertTrue(recordStop >= 0);
        assertTrue(eosQueue > recordStop && eosWait > eosQueue && join > eosWait);
        assertTrue(recordRelease > join && posted > recordRelease);
        assertTrue(fallback > posted && quit > fallback);
        assertFalse(cleanup.contains("aacEncoder.stop();"));

        String once = body(src, "private static void stopAndRelease(MediaCodec codec, AtomicBoolean released) {");
        assertTrue(once.contains("if (!released.compareAndSet(false, true)) return;"));

        // Like the old drain loop: idle-based bound, capped.
        String tail = body(src, "private boolean awaitDrainTail(CountDownLatch eos) {");
        assertTrue(tail.contains("Math.max(start, lastFrameNanos) + EOS_IDLE_MS * 1_000_000L"));
        assertTrue(tail.contains("start + EOS_MAX_MS * 1_000_000L"));
        assertTrue(tail.contains("awaitFully(eos,"));
        // An interrupted stop() cannot cut the waits that guard the codec.
        String fully = body(src, "private static boolean awaitFully(CountDownLatch latch, long timeoutNanos) {");
        assertTrue(fully.contains("interrupted = true;"));
        assertTrue(fully.contains("if (interrupted) Thread.currentThread().interrupt();"));
        assertTrue(cleanup.contains("done = awaitFully(teardown, CODEC_TEARDOWN_WAIT_MS * 1_000_000L);"));
        assertTrue(src.contains("private static final long EOS_IDLE_MS = 100L;"));
        assertTrue(body(src, "private void onEncodedFrame(MediaCodec codec, int index, MediaCodec.BufferInfo info) {")
                .contains("lastFrameNanos = System.nanoTime();"));
    }

    private static String body(String src, String opening) {
        int start = src.indexOf(opening);
        assertTrue("missing " + opening, start >= 0);
        int end = src.indexOf("\n    }\n", start);
        assertTrue(end > start);
        return src.substring(start, end);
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
