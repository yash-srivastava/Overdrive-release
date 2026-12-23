package com.overdrive.app.surveillance;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/** Scalar counters for one smart-surveillance arm. No frame or slot data is retained. */
final class FoveatedExposure {
    static final int ELIGIBLE = 0;
    private static final int MISS_HEARTBEAT = 1;
    private static final int MISS_NEAR = 2;
    private static final int MISS_PROBE = 3;
    private static final int MISS_SOURCE_OR_CENTROID = 4;
    static final int POLL_NULL = 5;
    static final int POLL_STALE = 6;
    static final int POLL_HIT = 7;
    static final int SERVICE_ATTEMPT = 8;
    static final int SERVICE_RETURNED = 9;
    private static final int PUBLISHED_FRESH = 10;
    private static final int PUBLISHED_EXPIRED = 11;
    private static final int PUBLISHED_UNKNOWN = 12;
    private static final int DETECT_MOSAIC = 13;
    private static final int DETECT_FOVEATED = 14;
    private static final int DETECT_OTHER = 15;
    private static final int EXPIRED_BEFORE_COPY = 16;
    private static final int TRACKER_SNAPSHOT_NO_AFFINE = 17;
    private static final int TRACKER_SNAPSHOT_UNKNOWN_AGE = 18;
    private static final int TRACKER_SNAPSHOT_SEED_AGE = 19;
    private static final int TRACKER_SNAPSHOT_TOO_OLD = 20;

    private static final String[] NAMES = {
        "eligible", "missHeartbeat", "missNear", "missProbe", "missSourceOrCentroid",
        "pollNull", "pollStale", "pollHit", "serviceAttempt", "serviceReturned",
        "publishFresh", "publishExpired", "publishUnknown", "detect320x240",
        "detect640x480", "detectOther", "expiredBeforeCopy",
        "trackerSnapshotNoAffine", "trackerSnapshotUnknownAge",
        "trackerSnapshotSeedAge", "trackerSnapshotTooOld",
    };
    private final AtomicLongArray counts = new AtomicLongArray(NAMES.length);
    private static final long PARTIAL_INTERVAL_NS = 30_000_000_000L;
    private static final AtomicLong NEXT_ARM_TOKEN = new AtomicLong();

    private final long armToken = NEXT_ARM_TOKEN.incrementAndGet();
    private final long startedNs;
    private long lastPartialElapsedNs;
    private volatile boolean closed;

    FoveatedExposure() {
        this(System.nanoTime());
    }

    FoveatedExposure(long startedNs) {
        this.startedNs = startedNs;
    }

    /** Cumulative observation while armed; increments and final close remain independent. */
    synchronized String partial(long nowNs) {
        long elapsedNs = nowNs - startedNs;
        if (closed || elapsedNs < 0 || elapsedNs - lastPartialElapsedNs < PARTIAL_INTERVAL_NS) return null;
        StringBuilder summary = new StringBuilder(280);
        summary.append("arm=").append(armToken).append(" elapsedMs=").append(elapsedNs / 1_000_000L);
        for (int i = 0; i < NAMES.length; i++) {
            summary.append(' ').append(NAMES[i]).append('=').append(counts.get(i));
        }
        // Close retires the cells. Discard a sample that raced the retirement.
        if (closed) return null;
        lastPartialElapsedNs = elapsedNs;
        return summary.toString();
    }

    void increment(int bucket) {
        if (closed) return;
        long before;
        do {
            before = counts.get(bucket);
            if (before < 0 || before == Long.MAX_VALUE) return;
        } while (!counts.compareAndSet(bucket, before, before + 1));
    }

    void miss(boolean heartbeat, boolean near, boolean probe) {
        increment(heartbeat ? MISS_HEARTBEAT : near ? MISS_NEAR : probe ? MISS_PROBE : MISS_SOURCE_OR_CENTROID);
    }

    void beforeCopy(long nowNanos, long captureNanos, long staleNanos) {
        if (captureNanos > 0 && nowNanos - captureNanos > staleNanos) increment(EXPIRED_BEFORE_COPY);
    }

    void published(long publishedNanos, long captureNanos, long staleNanos) {
        increment(captureNanos <= 0 ? PUBLISHED_UNKNOWN
                : publishedNanos - captureNanos > staleNanos ? PUBLISHED_EXPIRED : PUBLISHED_FRESH);
    }

    void detectorInput(int width, int height) {
        increment(width == 320 && height == 240 ? DETECT_MOSAIC
                : width == 640 && height == 480 ? DETECT_FOVEATED : DETECT_OTHER);
    }

    void trackerSnapshot(boolean hasAffine, long dispatchAgeNanos, long maxSeedAgeNanos) {
        increment(!hasAffine ? TRACKER_SNAPSHOT_NO_AFFINE
                : dispatchAgeNanos < 0 ? TRACKER_SNAPSHOT_UNKNOWN_AGE
                : dispatchAgeNanos <= maxSeedAgeNanos ? TRACKER_SNAPSHOT_SEED_AGE
                : TRACKER_SNAPSHOT_TOO_OLD);
    }

    /** Called once by the serialized arm lifecycle, after detaching this session. */
    String close() {
        if (closed) return null;
        closed = true;
        StringBuilder summary = new StringBuilder(240);
        for (int i = 0; i < NAMES.length; i++) {
            if (i != 0) summary.append(' ');
            summary.append(NAMES[i]).append('=').append(counts.getAndSet(i, -1L));
        }
        return summary.toString();
    }
}
