package com.overdrive.app.safekeep;

import com.overdrive.app.safekeep.util.TokenBucket;

/**
 * Uploads yield to recorder backpressure, live view, blind spot and voice.
 * Consulted before dispatch, before every chunk and during disk reads.
 */
public final class Governor {

    private static final long RECORDER_LAG_PAUSE_MS = 1500;
    private static final int QUEUE_DEPTH_PAUSE = 180; // 30% of the 600-slot muxer queue
    private static final long HEALTHY_HOLD_MS = 10_000;
    private static final long MAX_RECORDER_WAIT_MS = 30_000;

    private final TokenBucket bucket = new TokenBucket(0);
    // elapsedRealtime() cannot jump when the head unit corrects its wall clock.
    // -1 means the recorder has not reported an unhealthy interval.
    private long unhealthyAtElapsed = -1L;
    private long eventStartedAtElapsed = -1L;
    private boolean eventWasActive;
    private boolean wasWriting;
    private long lastDrops = -1;
    private long lastOemDrops = -1;

    public TokenBucket bucket() {
        return bucket;
    }

    /** Null when a chunk may proceed; class 0 is exempt from event and interactive holds. */
    public synchronized String backpressure(SafeKeepConfig cfg, UploadSignals.Snap s, int pclass) {
        return backpressure(cfg, s, pclass, false);
    }

    synchronized String backpressure(SafeKeepConfig cfg, UploadSignals.Snap s, int pclass, boolean restricted) {
        return backpressure(cfg, s, UploadSignals.recorderSnapshot(), pclass, restricted,
                android.os.SystemClock.elapsedRealtime());
    }

    synchronized String backpressure(SafeKeepConfig cfg, UploadSignals.Snap s, int pclass, long nowElapsed) {
        return backpressure(cfg, s, s, pclass, false, nowElapsed);
    }

    private String backpressure(SafeKeepConfig cfg, UploadSignals.Snap s, UploadSignals.Snap recorder,
                                int pclass, boolean restricted, long nowElapsed) {
        String hold = recorderBackpressure(recorder, pclass, restricted, nowElapsed);
        return hold != null ? hold : interactiveBackpressure(cfg, s, pclass);
    }

    static String interactiveBackpressure(SafeKeepConfig cfg, UploadSignals.Snap s, int pclass) {
        if (pclass >= 1) {
            if (cfg.limits.pauseForLiveView && s.liveView) return "live_view";
            if (s.interactive()) return "interactive";
        }
        return null;
    }

    /** Recorder-only gate, also used within a chunk and during digest rebuilds. */
    synchronized String recorderBackpressure(UploadSignals.Snap s, int pclass, boolean restricted,
                                            long nowElapsed) {
        // A replacement encoder can reset its counter; a nonzero new value is also pressure.
        boolean dropped = (lastDrops >= 0 && s.drops > 0 && s.drops != lastDrops)
                || (lastOemDrops >= 0 && s.oemDrops > 0 && s.oemDrops != lastOemDrops);
        lastDrops = s.drops;
        lastOemDrops = s.oemDrops;
        if (!s.eventActive) {
            eventStartedAtElapsed = -1L;
        } else if (!eventWasActive || (s.writing && !wasWriting)) {
            eventStartedAtElapsed = nowElapsed;
        }
        eventWasActive = s.eventActive;
        wasWriting = s.writing;
        if (s.recorderTransition || ((s.writing || s.eventActive)
                && (s.writerLagMs > RECORDER_LAG_PAUSE_MS || s.queueDepth > QUEUE_DEPTH_PAUSE || dropped))) {
            unhealthyAtElapsed = nowElapsed;
        }
        if (SafeKeepTiming.withinHold(nowElapsed, unhealthyAtElapsed, HEALTHY_HOLD_MS)) {
            return "recorder_busy";
        }
        if (pclass >= 1 && (SafeKeepTiming.withinHold(nowElapsed, eventStartedAtElapsed, HEALTHY_HOLD_MS)
                || (s.eventActive && restricted))) {
            return "event_recording";
        }
        return null;
    }

    /** Short recorder holds may stall a running transfer, but never a restricted active event. */
    static boolean canWaitForRecorder(UploadSignals.Snap s, int pclass, boolean restricted,
                                      long nowElapsed, long waitStarted) {
        return !(pclass >= 1 && restricted && s.eventActive)
                && SafeKeepTiming.withinHold(nowElapsed, waitStarted, MAX_RECORDER_WAIT_MS);
    }

    /** Shared disk budget; event detection can precede the encoder's writing flag. */
    static int diskRate(UploadSignals.Snap s) {
        return (s.writing || s.eventActive ? 2 : 8) * 1024 * 1024;
    }

    /** Two transfers only on unmetered, parked, quiet links; otherwise one. */
    public int maxWorkers(SafeKeepConfig cfg, UploadSignals.Snap s) {
        boolean quiet = s.unmetered() && s.parked && !s.eventActive && !s.liveView && !s.interactive();
        return quiet ? cfg.limits.maxConcurrent : 1;
    }

    /** Chunk size targeting ~4 s of transfer, aligned to 1280 KiB (Drive 256 KiB × OneDrive 320 KiB). */
    public static int suggestChunk(double bytesPerSec) {
        final int unit = 1280 * 1024;
        final int min = 5 * 1024 * 1024;
        final int max = 20 * 1024 * 1024;
        // Unknown throughput: start small so the next gate check comes soon; later chunks resize.
        if (bytesPerSec <= 0) return min;
        long want = (long) (bytesPerSec * 4);
        long aligned = Math.max(min, Math.min(max, (want / unit) * unit));
        return (int) Math.max(min, aligned - (aligned % unit));
    }
}
