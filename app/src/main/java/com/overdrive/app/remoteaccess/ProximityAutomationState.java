package com.overdrive.app.remoteaccess;

/**
 * Read-only roster proximity state for automations: Away needs a confirmed Near visit first, and
 * stale evidence never starts an Away episode. Never requests power or lock changes.
 */
public final class ProximityAutomationState {
    /**
     * How long a started Away survives readings that are neither a confirmed Near nor a confirmed Away,
     * counted from the last confirmed Away: one sample above the away threshold, or a disconnection that
     * is still being confirmed (two reads three seconds apart). Without it one such reading ended the
     * episode, so a rule with a delay lost its Away and could not get it back until the next Near.
     */
    public static final long AWAY_HOLD_MS = 10_000L;
    private static final long NO_TIME = Long.MIN_VALUE;

    private String last = "unknown";
    private boolean visitedNear;
    private boolean awayEpisode;
    private long lastAwayMs = NO_TIME;

    /**
     * The new state, or null if unchanged. A briefly unknown phone keeps the visit while evidence is
     * fresh; callers forgetVisit() on stale evidence or movement so Away needs a new confirmed Near.
     */
    public String observe(boolean anyConfirmedNear, boolean allConfirmedAway) {
        return observe(anyConfirmedNear, allConfirmedAway, NO_TIME, () -> false);
    }

    /**
     * As {@link #observe(boolean, boolean)}, but a started Away is kept for up to {@link #AWAY_HOLD_MS}
     * while {@code stillDeparting} says every phone still reads as leaving and no key is detected. It is
     * asked only for a reading inside a held Away.
     */
    public String observe(boolean anyConfirmedNear, boolean allConfirmedAway, long nowMs,
            java.util.function.BooleanSupplier stillDeparting) {
        String next;
        if (anyConfirmedNear) {
            visitedNear = true;
            awayEpisode = false;
            next = "near";
        } else if (allConfirmedAway && (visitedNear || awayEpisode)) {
            visitedNear = false;
            awayEpisode = true;
            lastAwayMs = nowMs;
            next = "away";
        } else if (awayEpisode && nowMs != NO_TIME && lastAwayMs != NO_TIME && nowMs >= lastAwayMs
                && nowMs - lastAwayMs <= AWAY_HOLD_MS && stillDeparting.getAsBoolean()) {
            next = "away";
        } else {
            awayEpisode = false;
            next = "unknown";
        }
        if (last.equals(next)) return null;
        last = next;
        return next;
    }

    /**
     * Whether one phone's automation reading still looks like it is leaving: the evaluator holds Away
     * (a weak or missing sample inside its hysteresis), or a disconnection is being confirmed. A phone
     * whose readings already point back to Near never counts.
     */
    public static boolean departing(String state, String reason, String candidate) {
        if ("NEAR".equals(candidate)) return false;
        return "AWAY".equals(state)
                || "UNKNOWN".equals(state) && "confirming_disconnection".equals(reason);
    }

    /** DrivingSafetyGuard reports verified movement independently of the automation rules. */
    public static boolean moving(String movementBlockReason) {
        return "moving".equals(movementBlockReason) || "not_park".equals(movementBlockReason);
    }

    /** Use the shared movement gate, including its GPS fallback for missing OEM speed. */
    public static boolean safeForPresence(int power, String movementBlockReason) {
        if (power < 0 || moving(movementBlockReason)) return false;
        // A confirmed power-off sample tolerates unavailable parked sensors. Power-on
        // requires DrivingSafetyGuard's authoritative stationary/Park confirmation.
        return power == 0 || movementBlockReason == null;
    }

    /** Invalidate departure history without changing the externally published state. */
    public void forgetVisit() {
        visitedNear = false;
        awayEpisode = false;
        lastAwayMs = NO_TIME;
    }

    /** Motion must not publish Unknown or re-fire Near when the car next stops. */
    public void holdWhileMoving() {
        forgetVisit();
    }

    /** Forget observations when the configuration changes; true if a state was cleared. */
    public boolean reset() {
        boolean changed = !"unknown".equals(last);
        last = "unknown";
        forgetVisit();
        return changed;
    }
}
