package com.overdrive.app.remoteaccess;

/** Read-only physical key evidence for automations; never changes the access evaluator. */
public final class KeyFobAutomationState {
    // A confirmed unlock can stop the passive receiver before the driver opens the door.
    public static final long ENTRY_MS = 15_000L;
    private static final long FRESH_MS = KeyFobEventEvaluator.FRESH_MS;
    private String state = "unknown", instance = "";
    private long generation = -1, eventAt = -1, heartbeat = -1, scopeAt = -1;
    private int lock = -1;
    private boolean entry, sourceLost, seenEvidence;
    private KeyFobEventEvaluator evaluator;
    private long revision = -1, quietUntil = -1;

    /** Settings changes hide evidence without manufacturing a transition. */
    public void bind(KeyFobEventEvaluator owner, long nextRevision) {
        if (evaluator == owner && revision == nextRevision) return;
        evaluator = owner;
        revision = nextRevision;
        resetEvidence();
        sourceLost = false;
    }

    /** Independent of the actuator evaluator's one-frame quiet suppression. */
    public void confirmedLock(long now, long quietMs) {
        quietUntil = now + Math.max(0L, quietMs);
        expire();
        entry = false;
    }

    /** True for loss of previously seen evidence or ineligible scope, not lease expiry. */
    public boolean sourceLost() { return sourceLost; }

    public void clear() {
        resetEvidence();
        sourceLost = seenEvidence;
    }

    private void expire() {
        state = "unknown";
        eventAt = -1;
    }

    private void resetEvidence() {
        state = "unknown";
        instance = "";
        generation = eventAt = heartbeat = scopeAt = -1;
        lock = -1;
        entry = false;
    }

    /** Only call for an observation accepted by the native event evaluator. */
    public void observe(KeyFobEventEvaluator.Observation reading,
                        KeyFobEventEvaluator.Snapshot evaluated, long now) {
        current(now); // An expired visit cannot be revived by a heartbeat or an unlock.
        if (reading.power != 0
                || (reading.driverLock != 1 && reading.driverLock != 2)) {
            clear();
            return;
        }
        if (!fresh(reading.scopeElapsed, now)) {
            expire();
            return;
        }
        boolean same = instance.equals(reading.instance);
        boolean sameGeneration = same && generation == reading.generation;
        boolean pausedForUnlock = !reading.active && !reading.registered && !reading.tableRegistered
                && "vehicle_not_locked".equals(reading.reason) && reading.driverLock == 1;
        boolean unlockHandoff = "near".equals(state) && same && reading.driverLock == 1
                && (entry || lock == 2)
                && (sameGeneration || (lock == 2 && pausedForUnlock
                        && reading.generation == generation + 1));

        if (!sameGeneration && !unlockHandoff && !instance.isEmpty()) clear();
        if (!evaluated.active && !pausedForUnlock) {
            clear();
            return;
        }
        if (pausedForUnlock && !unlockHandoff) expire();

        if (unlockHandoff) entry = true;
        if (reading.driverLock == 2 && entry) { expire(); entry = false; } // Relock ends the entry window.
        if (evaluated.active && evaluated.fresh
                && (("near".equals(state) && "AWAY".equals(evaluated.state))
                || ("away".equals(state) && "NEAR".equals(evaluated.state)))) {
            expire(); // Contradictory access evidence is not an automation event by itself.
        }
        if (evaluated.active && "event".equals(evaluated.newness) && reading.mask != 0) {
            if (evaluated.fresh && fresh(reading.eventElapsed, now)
                    && reading.mask == 8 && "NEAR".equals(evaluated.state)
                    && now >= quietUntil && reading.eventElapsed >= quietUntil
                    && !"post_lock_quiet".equals(evaluated.reason)) {
                seenEvidence = true;
                sourceLost = false;
                state = "near";
                eventAt = reading.eventElapsed;
                entry = unlockHandoff;
            } else if (evaluated.fresh && fresh(reading.eventElapsed, now)
                    && reading.mask == 4 && "AWAY".equals(evaluated.state)) {
                quietUntil = -1;
                seenEvidence = true;
                sourceLost = false;
                state = "away";
                eventAt = reading.eventElapsed;
                entry = false;
            } else if (reading.mask == 4 || reading.mask == 8) {
                // A stale or quiet-suppressed native frame is not a new Unknown edge.
                expire();
            } else {
                clear();
            }
        }

        instance = reading.instance;
        generation = reading.generation;
        heartbeat = now;
        scopeAt = reading.scopeElapsed;
        lock = reading.driverLock;
    }

    /** Returns Unknown on silence, stale scope or loss of the bounded entry lease. */
    public String current(long now) {
        if (!"unknown".equals(state) && (now < eventAt || now >= expiresAt())) expire();
        return state;
    }

    /** Elapsed-realtime deadline; heartbeats cannot extend the original native event lease. */
    public long expiresAt() {
        return Math.min(eventAt + (entry ? ENTRY_MS : FRESH_MS),
                Math.min(heartbeat + FRESH_MS, scopeAt + FRESH_MS));
    }

    private static boolean fresh(long observed, long now) {
        return observed >= 0 && observed <= now && now - observed < FRESH_MS;
    }
}
