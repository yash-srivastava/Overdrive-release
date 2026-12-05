package com.overdrive.app.camera;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.surveillance.SurveillanceEngineGpu;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AiLaneWorker — runs sentry.processFrame() on a dedicated thread so the
 * GL render loop doesn't block on V2 motion native + downstream AI work.
 *
 * Flow:
 *   GL thread: downscaler.readPixelsDirect(textureId) → byte[]
 *   GL thread: aiWorker.submitFrame(byte[]) — non-blocking, drops frame if busy
 *   Worker thread: sentry.processFrame(byte[]) — V2 motion native +
 *                  any further async dispatch (YOLO already runs on its
 *                  own aiExecutor inside SurveillanceEngineGpu)
 *
 * Drop-not-queue policy: at fixed AI cadence (V2 motion is throttled to
 * 10 fps internally via MOTION_PROCESS_INTERVAL_MS) we never want to
 * build up a backlog. AiLaneGl only reads a frame while this worker is idle;
 * DirectRgbReadback owns and reuses its output array(s) after processing ends.
 */
public final class AiLaneWorker {

    private static final DaemonLogger logger = DaemonLogger.getInstance("AiLaneWorker");

    private final ExecutorService executor;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    private volatile SurveillanceEngineGpu sentry;

    private volatile long droppedFrames = 0;
    private volatile long processedFrames = 0;

    public AiLaneWorker() {
        // Sentry motion analysis: behind the camera, with the models.
        this.executor = Executors.newSingleThreadExecutor(
                com.overdrive.app.daemon.DaemonThreads.factory("AiLaneWorker", com.overdrive.app.daemon.DaemonThreads.Work.INFERENCE));
    }

    /** Bind/unbind the sentry. Null detaches; safe to call from GL thread. */
    public void setSentry(SurveillanceEngineGpu sentry) {
        this.sentry = sentry;
    }

    /**
     * Submit an RGB frame for AI processing. Non-blocking. If the worker is
     * still processing the previous frame, the new frame is dropped. Returns
     * true if the frame was queued, false if dropped.
     */
    public boolean submitFrame(byte[] rgbFrame) {
        if (rgbFrame == null || shutdown.get()) return false;
        SurveillanceEngineGpu s = sentry;
        if (s == null || !s.isActive()) return false;
        if (!busy.compareAndSet(false, true)) {
            droppedFrames++;
            return false;
        }
        Runnable task = () -> {
            try {
                SurveillanceEngineGpu sNow = sentry;
                if (sNow != null && sNow.isActive()) {
                    sNow.processFrame(rgbFrame);
                    processedFrames++;
                    com.overdrive.app.surveillance.CameraLoadProbe.noteAiFrame();
                }
            } catch (Throwable t) {
                logger.warn("AI lane processing error: " + t.getMessage());
            } finally {
                busy.set(false);
            }
        };
        try {
            executor.execute(task);
            return true;
        } catch (Throwable t) {
            busy.set(false);
            return false;
        }
    }

    /** Diagnostic counters for the periodic Stats log. */
    public long getDroppedFrames() {
        return droppedFrames;
    }

    public long getProcessedFrames() {
        return processedFrames;
    }

    /**
     * Returns true when the worker is mid-processFrame and a new submit
     * would be dropped. The GL render loop uses this to skip the expensive
     * readPixelsDirect path entirely on frames that would be dropped anyway,
     * avoiding 1.2 MB readback + Java RGBA→RGB Y-flip + the GPU pipeline
     * flush that glReadPixels forces. V2 motion is throttled to ~10 fps
     * internally (MOTION_PROCESS_INTERVAL_MS=100), so at 30 fps camera the
     * worker is busy ~67% of frames — skipping readback on those frames
     * cuts GL-thread load by ~2/3 without losing any motion detection.
     *
     * Cheap atomic read; safe to call from the GL thread every iteration.
     */
    public boolean isBusy() {
        return busy.get();
    }

    public void resetCounters() {
        droppedFrames = 0;
        processedFrames = 0;
    }

    /** Shutdown — drains in-flight work, then refuses new submissions. */
    public void shutdown() {
        if (!shutdown.compareAndSet(false, true)) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
