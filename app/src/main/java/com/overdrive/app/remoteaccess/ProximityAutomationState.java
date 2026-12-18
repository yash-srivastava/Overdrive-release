package com.overdrive.app.remoteaccess;

/**
 * Read-only roster proximity state for automations: Away needs a confirmed Near visit first, and
 * stale evidence never starts an Away episode. Never requests power or lock changes.
 */
public final class ProximityAutomationState {
    /**
     * How long a started Away survives readings that still say "leaving" without confirming Away,
     * counted from the last check that found every phone confirmed away: one sample above the away
     * threshold while the median stays below it, a missed RSSI read and the samples that re-confirm
     * Away after it, or a disconnection still being confirmed (two reads three seconds apart). Without
     * it one such reading ended the episode, so a rule with a delay lost its Away for good.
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

    /** Weak or missed samples in a row a held Away rides out; the next one is the phone coming back. */
    public static final int MAX_WEAK_SAMPLES = 1;

    /**
     * One phone's samples since it was last confirmed away, for the Away hold. {@link #note} runs on
     * every presence update, so a sample already noted (the 5 s tick re-reading it) changes nothing.
     * A second weak or missed sample in a row, or a connection after a drop (the phone back in range),
     * ends the hold whatever the median window is.
     */
    public static final class PhoneHold {
        private long sampleMs = Long.MIN_VALUE;
        private int weakSamples;
        private boolean dropped;
        private boolean returned;

        /** {@code rawRssi} null is a missed read; {@code sampleMs} is the sample's accepted time. */
        public void note(boolean confirmedAway, boolean connected, long sampleMs, Integer rawRssi,
                int awayThreshold) {
            if (confirmedAway) {
                weakSamples = 0;
                returned = false;
                dropped = !connected;
                this.sampleMs = sampleMs;
                return;
            }
            if (sampleMs == this.sampleMs) return;
            this.sampleMs = sampleMs;
            if (!connected) dropped = true;
            else if (dropped) returned = true;
            else if (rawRssi == null || rawRssi > awayThreshold) weakSamples++;
            else weakSamples = 0;
        }

        /** Whether this phone's latest reading may keep a started Away. */
        public boolean leaving(String state, String reason, String candidate, Double departureMedian,
                int awayThreshold) {
            return !returned && weakSamples <= MAX_WEAK_SAMPLES
                    && departing(state, reason, candidate, departureMedian, awayThreshold);
        }

        public void clear() {
            sampleMs = Long.MIN_VALUE;
            weakSamples = 0;
            dropped = false;
            returned = false;
        }
    }

    /**
     * Whether one phone's automation reading still says it is leaving. A median back above the away
     * threshold (the phone coming back, even before Near) or a Near candidate never counts, and
     * neither does an Unknown reading other than a missed read or a disconnection being confirmed.
     * {@code departureMedian} is the snapshot's departureFilteredRssi.
     */
    public static boolean departing(String state, String reason, String candidate, Double departureMedian,
            int awayThreshold) {
        if ("NEAR".equals(candidate)) return false;
        if ("UNKNOWN".equals(state)) {
            return "confirming_disconnection".equals(reason) || "missing_signal".equals(reason);
        }
        boolean leaving = "AWAY".equals(state) || "TRANSITION".equals(state) && "AWAY".equals(candidate);
        return leaving && departureMedian != null && departureMedian <= awayThreshold;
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
