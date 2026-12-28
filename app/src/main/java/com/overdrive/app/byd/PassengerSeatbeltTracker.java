package com.overdrive.app.byd;

/**
 * Resolves the front-passenger belt getter's ambiguous value.
 *
 * <p>On affected BYD firmware, getter value {@code 1} is ambiguous: it can be a real buckle or
 * the idle value of an empty seat. It is trusted only inside a door-bounded session that has
 * already produced a getter value {@code 0}. Independent occupancy refines that rule when
 * available: a confirmed empty seat blocks/revokes trust, while an unavailable occupancy source
 * fails open so trims without that sensor can still detect a real {@code 0 -> 1} buckle.
 * Typed SDK callbacks remain authoritative and temporarily override a lagging getter.
 */
final class PassengerSeatbeltTracker {
    static final long CALLBACK_OVERRIDE_MS = 2_000L;
    private static final int CALLBACK_BURST_CHANGES = 4;
    private static final long CALLBACK_BURST_MS = 2_000L;

    enum CallbackResult {
        CHANGED, UNCHANGED, QUARANTINED_CHANGED, QUARANTINED_UNCHANGED, INVALID;

        boolean changed() {
            return this == CHANGED || this == QUARANTINED_CHANGED;
        }

        boolean publishable() {
            return this == CHANGED || this == UNCHANGED;
        }
    }

    private enum Phase {
        AWAITING_CONFIRMED_UNBUCKLED,
        DOOR_OPEN,
        TRACKING
    }

    static final class Reading {
        final int beltState;
        final int automationState;
        final boolean buckledGetterTrusted;
        final boolean callbackAuthoritative;

        Reading(int beltState, int automationState, boolean buckledGetterTrusted,
                boolean callbackAuthoritative) {
            this.beltState = beltState;
            this.automationState = automationState;
            this.buckledGetterTrusted = buckledGetterTrusted;
            this.callbackAuthoritative = callbackAuthoritative;
        }
    }

    private Phase phase = Phase.AWAITING_CONFIRMED_UNBUCKLED;
    private int pendingCallbackState = BydVehicleData.UNAVAILABLE;
    private long pendingCallbackAtMs;
    private int lastCallbackState = BydVehicleData.UNAVAILABLE;
    private final long[] callbackChangesAtMs = new long[CALLBACK_BURST_CHANGES];
    private int callbackChangeCount;
    private int nextCallbackChange;
    private long lastCallbackChangeAtMs;
    private boolean callbackQuarantined;

    synchronized Reading resolveGetter(int getterState, int independentOccupancy) {
        return resolveGetter(getterState, independentOccupancy, monotonicMs());
    }

    synchronized Reading resolveGetter(
            int getterState, int independentOccupancy, long nowMs) {
        expireCallbackBurst(nowMs);
        if (callbackQuarantined) {
            // A flapping callback can also invalidate the session used to trust the getter.
            // Withhold both until the source has been quiet long enough to establish a new one.
            return new Reading(BydVehicleData.UNAVAILABLE, BydVehicleData.UNAVAILABLE,
                    false, false);
        }
        if (isBeltState(pendingCallbackState)) {
            int callbackState = pendingCallbackState;
            if (getterState == callbackState) {
                clearPendingCallback();
                return new Reading(callbackState, callbackState, true, true);
            }
            if (nowMs >= pendingCallbackAtMs
                    && nowMs - pendingCallbackAtMs <= CALLBACK_OVERRIDE_MS) {
                return new Reading(callbackState, callbackState, true, true);
            }
            // A callback is an observed edge, but it must not mask a later getter transition
            // forever if this firmware never converges the getter to the callback value.
            clearPendingCallback();
        }

        if (independentOccupancy == 0 && phase != Phase.DOOR_OPEN) {
            phase = Phase.AWAITING_CONFIRMED_UNBUCKLED;
        }

        if (getterState == 0) {
            // A 0 while the door is open may still be published, but it cannot establish the next
            // passenger session. Once the door is closed, arm unless a working occupancy sensor
            // explicitly says the seat is empty. UNAVAILABLE must fail open: field trims exist
            // where getPassengerStatus never supplies a valid value, and otherwise a real 0 -> 1
            // buckle can never be detected.
            boolean occupancyAllowsSession =
                    independentOccupancy == 1
                            || independentOccupancy == BydVehicleData.UNAVAILABLE;
            if (phase != Phase.DOOR_OPEN && occupancyAllowsSession) {
                phase = Phase.TRACKING;
            }
            return new Reading(0, 0, phase == Phase.TRACKING, false);
        }

        if (getterState == 1) {
            boolean trusted = phase == Phase.TRACKING;
            return new Reading(
                    1,
                    trusted ? 1 : BydVehicleData.UNAVAILABLE,
                    trusted,
                    false);
        }

        return new Reading(
                BydVehicleData.UNAVAILABLE,
                BydVehicleData.UNAVAILABLE,
                phase == Phase.TRACKING,
                false);
    }

    /**
     * Resolve the dedicated belt device's front-passenger value (#1868).
     *
     * <p>The dedicated {@code getSafetyBeltStatus(2)} getter has the same empty-seat ambiguity as
     * the Instrument getter: on a DiLink 5 Sealion 7 it reads {@code 1} with nobody in the seat and
     * {@code 0} only once someone sits down. So it goes through the same session rule as
     * {@link #resolveGetter}: a {@code 1} is reported as buckled only after a closed-door
     * {@code 0} in the current passenger session. On top of that, a confirmed-empty seat makes the
     * belt not applicable: both values are reported as unknown, never buckled or unbuckled.
     */
    synchronized Reading resolveDedicated(int dedicatedState, int independentOccupancy) {
        return resolveDedicated(dedicatedState, independentOccupancy, monotonicMs());
    }

    synchronized Reading resolveDedicated(
            int dedicatedState, int independentOccupancy, long nowMs) {
        Reading reading = resolveGetter(dedicatedState, independentOccupancy, nowMs);
        if (independentOccupancy != 0) return reading;
        return new Reading(
                reading.beltState,
                BydVehicleData.UNAVAILABLE,
                false,
                reading.callbackAuthoritative);
    }

    /** Record a typed SDK belt edge, withholding sustained rapid alternation. */
    synchronized CallbackResult recordCallback(int state) {
        return recordCallback(state, monotonicMs());
    }

    synchronized CallbackResult recordCallback(int state, long nowMs) {
        if (!isBeltState(state)) return CallbackResult.INVALID;
        expireCallbackBurst(nowMs);
        boolean changed = lastCallbackState != state;
        lastCallbackState = state;
        if (changed) {
            callbackChangesAtMs[nextCallbackChange] = nowMs;
            nextCallbackChange = (nextCallbackChange + 1) % CALLBACK_BURST_CHANGES;
            if (callbackChangeCount < CALLBACK_BURST_CHANGES) callbackChangeCount++;
            lastCallbackChangeAtMs = nowMs;
            if (callbackChangeCount == CALLBACK_BURST_CHANGES
                    && nowMs - callbackChangesAtMs[nextCallbackChange] <= CALLBACK_BURST_MS) {
                callbackQuarantined = true;
                clearPendingCallback();
                if (phase != Phase.DOOR_OPEN) phase = Phase.AWAITING_CONFIRMED_UNBUCKLED;
            }
        }
        if (callbackQuarantined) {
            return changed ? CallbackResult.QUARANTINED_CHANGED
                    : CallbackResult.QUARANTINED_UNCHANGED;
        }
        pendingCallbackState = state;
        pendingCallbackAtMs = nowMs;
        if (phase != Phase.DOOR_OPEN) {
            phase = Phase.TRACKING;
        }
        return changed ? CallbackResult.CHANGED : CallbackResult.UNCHANGED;
    }

    private void expireCallbackBurst(long nowMs) {
        if (callbackChangeCount == 0 || nowMs - lastCallbackChangeAtMs <= CALLBACK_BURST_MS) {
            return;
        }
        if (callbackQuarantined) lastCallbackState = BydVehicleData.UNAVAILABLE;
        callbackQuarantined = false;
        callbackChangeCount = 0;
        nextCallbackChange = 0;
    }

    /**
     * Apply a physical passenger-door edge.
     *
     * @return true when the tracker changed phase
     */
    synchronized boolean onPassengerDoorState(boolean open) {
        if (open) {
            if (phase == Phase.DOOR_OPEN) return false;
            phase = Phase.DOOR_OPEN;
            clearPendingCallback();
            lastCallbackState = BydVehicleData.UNAVAILABLE;
            return true;
        }

        if (phase != Phase.DOOR_OPEN) return false;
        phase = Phase.AWAITING_CONFIRMED_UNBUCKLED;
        clearPendingCallback();
        return true;
    }

    synchronized void reset() {
        phase = Phase.AWAITING_CONFIRMED_UNBUCKLED;
        clearPendingCallback();
        lastCallbackState = BydVehicleData.UNAVAILABLE;
        callbackQuarantined = false;
        callbackChangeCount = 0;
        nextCallbackChange = 0;
    }

    synchronized String diagnosticState() {
        return callbackQuarantined ? "CALLBACK_QUARANTINED" : phase.name();
    }

    private static boolean isBeltState(int state) {
        return state == 0 || state == 1;
    }

    private void clearPendingCallback() {
        pendingCallbackState = BydVehicleData.UNAVAILABLE;
        pendingCallbackAtMs = 0L;
    }

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
