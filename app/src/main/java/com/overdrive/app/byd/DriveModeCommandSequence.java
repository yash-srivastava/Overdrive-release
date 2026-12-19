package com.overdrive.app.byd;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Order of the drive-mode legs. On legacy units the daemon's own Energy write goes first, so a confirmed press
 * costs one SDK call instead of an app_process start. The standalone helper stays as the fallback; when it
 * writes but cannot tell Normal from Eco, the daemon confirms with its own readback instead of writing again.
 * A request stops at the next leg once a newer one has arrived.
 */
final class DriveModeCommandSequence {

    /** What the standalone helper reported. */
    enum HelperResult { CONFIRMED, WRITTEN_UNVERIFIED, FAILED }

    interface Legs {
        /** The daemon's own Energy write, confirmed within a short window. */
        boolean daemonWrite(int configMode);

        /** The standalone app_process helper. */
        HelperResult helper(int configMode);

        /** Readback only; never writes. */
        boolean confirm(int configMode);

        /** The in-process fallback chain. */
        boolean fallback(int configMode);
    }

    private static final long LOCK_POLL_MS = 50L;

    private DriveModeCommandSequence() {}

    static boolean run(int configMode, boolean daemonFirst, Legs legs, BooleanSupplier current) {
        if (!current.getAsBoolean()) return false;
        if (daemonFirst && legs.daemonWrite(configMode)) return true;
        if (!current.getAsBoolean()) return false;
        HelperResult helper = legs.helper(configMode);
        // The helper's write may still be landing, or may not show in the daemon's readback yet. A newer
        // request reads the car through that readback next, so let this write show there first.
        if (helper == HelperResult.CONFIRMED) {
            if (!current.getAsBoolean()) legs.confirm(configMode);
            return true;
        }
        if (helper == HelperResult.WRITTEN_UNVERIFIED && legs.confirm(configMode)) return true;
        if (!current.getAsBoolean()) return false;
        return legs.fallback(configMode);
    }

    /**
     * For a request that went around a stuck lock: the in-process legs may hang on the same HAL call, so
     * only the out-of-process helper runs.
     */
    static boolean runHelperOnly(int configMode, Legs legs, BooleanSupplier current) {
        return current.getAsBoolean() && legs.helper(configMode) == HelperResult.CONFIRMED;
    }

    static HelperResult helperResult(VehicleActuatorBridge.LaunchOutcome outcome) {
        if (outcome == VehicleActuatorBridge.LaunchOutcome.SUCCESS) return HelperResult.CONFIRMED;
        return outcome == VehicleActuatorBridge.LaunchOutcome.UNVERIFIED
                ? HelperResult.WRITTEN_UNVERIFIED : HelperResult.FAILED;
    }

    /**
     * One command at a time, so an older helper still running cannot land after a newer press. A waiting
     * request gives way as soon as a newer one arrives. If the holder has kept the lock for {@code stuckMs}
     * (a HAL call that never returns), the request runs {@code unlocked} instead of waiting forever.
     */
    static boolean runLatest(
            ReentrantLock lock,
            AtomicLong heldSinceMs,
            long stuckMs,
            LongSupplier clock,
            BooleanSupplier current,
            BooleanSupplier locked,
            BooleanSupplier unlocked) {
        try {
            while (!lock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (!current.getAsBoolean()) return false;
                long since = heldSinceMs.get();
                if (since > 0L && clock.getAsLong() - since >= stuckMs) {
                    return unlocked.getAsBoolean();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        heldSinceMs.set(Math.max(1L, clock.getAsLong()));
        try {
            return locked.getAsBoolean();
        } finally {
            heldSinceMs.set(0L);
            lock.unlock();
        }
    }
}
