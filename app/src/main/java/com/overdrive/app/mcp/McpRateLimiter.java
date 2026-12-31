package com.overdrive.app.mcp;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Token buckets for agent calls, in memory. A bucket holds up to {@code burst} calls and earns one back every
 * {@code periodMs}; {@link #acquire} spends one. Pass a monotonic clock ({@link #nowMs()}): a wall-clock change
 * then neither locks an agent out nor refills its budget. Bounded (idle keys are dropped) and thread-safe.
 */
public final class McpRateLimiter {

    /** Read tools: 60 a minute per token, 20 at once. */
    public static final String BUCKET_READ = "read";
    /** Control tools: 12 a minute per token, 4 at once. */
    public static final String BUCKET_CONTROL = "control";
    /** Camera stills: 6 a minute per token, 3 at once. */
    public static final String BUCKET_CAMERA = "camera";
    /** Waking the cameras for a still: one per 2 minutes for the whole car (key {@link #KEY_CAR}). */
    public static final String BUCKET_CAMERA_WAKE = "camera_wake";
    /** Every authenticated request: 240 a minute for the whole car, 60 at once (key {@link #KEY_CAR}). */
    public static final String BUCKET_CAR = "car";
    /** Refused tokens: 20 a minute for the whole car (key {@link #KEY_CAR}). */
    public static final String BUCKET_AUTH_FAIL = "auth_fail";

    /** The key of the car-wide buckets. */
    public static final String KEY_CAR = "car";

    /** More keys than this drops the idle ones (an idle bucket is full, the same as a new one). */
    static final int MAX_KEYS = 1024;

    private static final class Spec {
        final int burst;
        final long periodMs;

        Spec(int burst, long periodMs) {
            this.burst = burst;
            this.periodMs = periodMs;
        }

        long capacityMs() {
            return burst * periodMs;
        }
    }

    private static final Spec READ = new Spec(20, 1_000L);
    private static final Spec CONTROL = new Spec(4, 5_000L);
    private static final Spec CAMERA = new Spec(3, 10_000L);
    private static final Spec CAMERA_WAKE = new Spec(1, 120_000L);
    private static final Spec CAR = new Spec(60, 250L);
    private static final Spec AUTH_FAIL = new Spec(20, 3_000L);

    /** Earned time in ms: one call costs {@code spec.periodMs}; full at {@code spec.capacityMs()}. */
    private static final class Bucket {
        final Spec spec;
        long creditMs;
        long atMs;

        Bucket(Spec spec, long nowMs) {
            this.spec = spec;
            this.creditMs = spec.capacityMs();
            this.atMs = nowMs;
        }

        void refill(long nowMs) {
            long elapsed = nowMs - atMs;
            // A clock that went back earns nothing and counts on from the new time.
            if (elapsed > 0) {
                long room = spec.capacityMs() - creditMs;
                creditMs = elapsed >= room ? spec.capacityMs() : creditMs + elapsed;
            }
            atMs = nowMs;
        }

        boolean fullAt(long nowMs) {
            long elapsed = nowMs - atMs;
            return creditMs >= spec.capacityMs() || (elapsed > 0 && elapsed >= spec.capacityMs() - creditMs);
        }
    }

    // Access order, so the least recently used key goes first. Guarded by itself.
    private static final LinkedHashMap<String, Bucket> BUCKETS = new LinkedHashMap<>(64, 0.75f, true);

    private McpRateLimiter() {}

    /** Milliseconds on a monotonic clock, for {@link #acquire}. */
    public static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    /**
     * Spends one call of {@code bucket} for {@code key} (a token id, or {@link #KEY_CAR}). 0 = allowed; otherwise
     * the milliseconds until one is available again (nothing was spent). Never throws: a bucket that isn't one of
     * {@code BUCKET_*} gets the strictest per-token limit (camera's), so a misnamed one can't lift the limits.
     */
    public static long acquire(String key, String bucket, long nowMs) {
        Spec known = spec(bucket);
        Spec spec = known != null ? known : CAMERA;
        String k = (bucket == null ? "?" : bucket) + '\n' + (key == null ? "?" : key);
        synchronized (BUCKETS) {
            Bucket b = BUCKETS.get(k);
            if (b == null) {
                if (BUCKETS.size() >= MAX_KEYS) evictLocked(nowMs);
                b = new Bucket(spec, nowMs);
                BUCKETS.put(k, b);
            } else {
                b.refill(nowMs);
            }
            long cost = b.spec.periodMs;
            if (b.creditMs >= cost) {
                b.creditMs -= cost;
                return 0L;
            }
            return cost - b.creditMs;
        }
    }

    /** Whole seconds for a {@code Retry-After} / {@code retryAfterSec}, at least 1. */
    public static long retryAfterSec(long waitMs) {
        return Math.max(1L, (waitMs + 999L) / 1000L);
    }

    /** Calls a minute a bucket sustains (rounded down), e.g. 60 for {@link #BUCKET_READ}; 0 for an unknown one. */
    public static int perMinute(String bucket) {
        Spec spec = spec(bucket);
        return spec == null ? 0 : (int) (60_000L / spec.periodMs);
    }

    /** Calls a bucket allows at once; 0 for an unknown one. */
    public static int burst(String bucket) {
        Spec spec = spec(bucket);
        return spec == null ? 0 : spec.burst;
    }

    public static boolean knownBucket(String bucket) {
        return spec(bucket) != null;
    }

    private static Spec spec(String bucket) {
        if (bucket == null) return null;
        switch (bucket) {
            case BUCKET_READ: return READ;
            case BUCKET_CONTROL: return CONTROL;
            case BUCKET_CAMERA: return CAMERA;
            case BUCKET_CAMERA_WAKE: return CAMERA_WAKE;
            case BUCKET_CAR: return CAR;
            case BUCKET_AUTH_FAIL: return AUTH_FAIL;
            default: return null;
        }
    }

    // Full buckets first (dropping one changes nothing), then the least recently used.
    private static void evictLocked(long nowMs) {
        Iterator<Map.Entry<String, Bucket>> it = BUCKETS.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().fullAt(nowMs)) it.remove();
        }
        it = BUCKETS.entrySet().iterator();
        while (BUCKETS.size() >= MAX_KEYS && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    static int sizeForTest() {
        synchronized (BUCKETS) {
            return BUCKETS.size();
        }
    }

    /** Tests only: forget every bucket. */
    public static void resetForTest() {
        synchronized (BUCKETS) {
            BUCKETS.clear();
        }
    }
}
