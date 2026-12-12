package com.overdrive.app.surveillance;

import com.overdrive.app.byd.cloud.BydCloudDeterrent;

/**
 * Pure decisions behind the motion-triggered screen warning, kept free of I/O and
 * Android calls so they can be unit tested.
 */
final class ScreenDeterrentPolicy {

    /** Upper bound for the session cap and the cooldown, in seconds. */
    static final int MAX_LIMIT_SEC = 3600;

    private ScreenDeterrentPolicy() {}

    /**
     * Same trigger and zone rules as the cloud deterrent; the defaults ("any",
     * "follow") add no filter.
     */
    static boolean evidenceAllows(String trigger, String zone,
                                  boolean sawPerson, boolean sawMovingObject, float nearestRow) {
        return BydCloudDeterrent.triggerAllows(trigger, sawPerson, sawMovingObject)
                && BydCloudDeterrent.zoneAllows(zone, nearestRow);
    }

    /** True while a new session must wait; 0 cooldown, or no session shown yet, never blocks. */
    static boolean cooldownBlocks(long nowMs, long lastSessionEndMs, long cooldownMs) {
        return cooldownMs > 0 && lastSessionEndMs > 0 && nowMs - lastSessionEndMs < cooldownMs;
    }

    /** Deadline that keeps one continuous session within {@code maxSessionMs}; 0 means unlimited. */
    static long boundedDeadline(long wantedDeadlineMs, long sessionStartMs, long maxSessionMs) {
        if (maxSessionMs <= 0) return wantedDeadlineMs;
        return Math.min(wantedDeadlineMs, sessionStartMs + maxSessionMs);
    }

    /** Clamps a persisted seconds value into 0..{@link #MAX_LIMIT_SEC}. */
    static int clampLimitSeconds(int seconds) {
        return Math.max(0, Math.min(MAX_LIMIT_SEC, seconds));
    }
}
