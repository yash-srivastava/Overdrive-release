package com.overdrive.app.surveillance;

import com.overdrive.app.byd.cloud.BydCloudDeterrent;

/**
 * Pure decisions behind the motion-triggered screen warning, kept free of I/O and
 * Android calls so they can be unit tested.
 */
public final class ScreenDeterrentPolicy {

    /** Upper bound for the cooldown, in seconds. */
    static final int MAX_LIMIT_SEC = 3600;

    /**
     * Session cap bounds, in seconds (0 = off). The warning activity ends every session at 60 s
     * anyway, and a shorter cap than the input-capture start-up time would relaunch it every few
     * seconds.
     */
    public static final int MIN_SESSION_CAP_SEC = 10;
    public static final int MAX_SESSION_CAP_SEC = 60;

    /** A running warning asks for the screen this often, whatever the screen reads. */
    static final long WAKE_EVERY_MS = 5_000;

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

    /**
     * Whether to light the screen now: every {@link #WAKE_EVERY_MS}, and at once when it went dark after being lit. A
     * screen the last wake did not light waits for the next one.
     */
    static boolean wakeDue(long nowMs, long lastWakeMs, boolean dark, boolean litSinceWake) {
        return nowMs - lastWakeMs > WAKE_EVERY_MS || (dark && litSinceWake);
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

    /** True for a session cap the API accepts: 0 (off) or {@link #MIN_SESSION_CAP_SEC}..{@link #MAX_SESSION_CAP_SEC}. */
    public static boolean isValidSessionCapSeconds(int seconds) {
        return seconds == 0
                || (seconds >= MIN_SESSION_CAP_SEC && seconds <= MAX_SESSION_CAP_SEC);
    }

    /** Clamps a persisted cap the same way: anything above 0 lands in 10..60. */
    static int clampSessionCapSeconds(int seconds) {
        if (seconds <= 0) return 0;
        return Math.max(MIN_SESSION_CAP_SEC, Math.min(MAX_SESSION_CAP_SEC, seconds));
    }

    /**
     * Whether a session that the cap cut short still blocks a restart. It blocks until motion has
     * cleared: no motion call for at least {@code tailMs} before this one, so continuing motion
     * does not bring the screen back every cap seconds. The configured pause is checked
     * separately by {@link #cooldownBlocks} and applies on top when it is longer.
     */
    static boolean capRestartBlocks(boolean endedByCap, long nowMs, long prevMotionMs, long tailMs) {
        return endedByCap && prevMotionMs > 0 && nowMs - prevMotionMs < tailMs;
    }

    /** Clamps a persisted seconds value into 0..{@link #MAX_LIMIT_SEC}. */
    static int clampLimitSeconds(int seconds) {
        return Math.max(0, Math.min(MAX_LIMIT_SEC, seconds));
    }
}
