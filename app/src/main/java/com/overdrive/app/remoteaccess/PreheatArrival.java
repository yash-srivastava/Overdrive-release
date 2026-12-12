package com.overdrive.app.remoteaccess;

/** One authenticated phone's RSSI approach, observed independently of vehicle power and action gates. */
public final class PreheatArrival {
    private final ProximityEvaluator evaluator;

    public PreheatArrival(ProximityEvaluator.Config config) {
        evaluator = new ProximityEvaluator(config.forRssiArrival());
    }

    public static boolean watchConnection(long session, boolean unlockEnabled, boolean connected, String reason) {
        // A vehicle read may expire between reconnect approval and the observation relay.
        // Only the polling interval can use that unknown result. Arrival still needs fresh proof.
        return (session > 0 || session == -1L) && unlockEnabled && !connected && "attempt_accepted".equals(reason);
    }

    public void resetEvidence() {
        evaluator.reset();
    }

    public ProximityEvaluator.Snapshot observe(String address, Integer rssi, long observed,
            boolean connected, BluetoothConnectionEvidence proof) {
        return evaluator.observeRssiArrival(address, rssi, observed, connected, proof).arrivalOnly();
    }

    /** Consume the transition even when a gate blocks it. Later Near samples only maintain its lease. */
    public static boolean canStart(ProximityEvaluator.Snapshot reading, boolean eligible, long session,
            long observed, BluetoothConnectionEvidence proof) {
        return eligible && reading.event == ProximityEvaluator.Event.ARRIVAL && proof != null
                && (session <= 0 || (observed > session / 1_000_000L
                        && proof.observedAtElapsedMs > session / 1_000_000L));
    }
}
