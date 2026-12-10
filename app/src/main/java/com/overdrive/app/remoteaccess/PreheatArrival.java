package com.overdrive.app.remoteaccess;

/** Per-phone presence history isolated from ordinary OFF and powered parking decisions. */
public final class PreheatArrival {
    private final ProximityEvaluator evaluator;
    private long session;

    public PreheatArrival(ProximityEvaluator.Config config) {
        evaluator = new ProximityEvaluator(config.requiringPriorAway());
    }

    /** Source revocation discards presence history while retaining the newest OEM session id. */
    public void resetEvidence() {
        evaluator.reset();
    }

    public ProximityEvaluator.Snapshot observe(long current, String address, Integer rssi, long observed,
            boolean connected, boolean eligible, BluetoothConnectionEvidence proof) {
        if (current > session) {
            evaluator.reset();
            session = current;
        }
        // Native samples use whole milliseconds. Exclude an ambiguous sample in the start millisecond.
        boolean inSession = current > 0 && current == session && proof != null
                && proof.observedAtElapsedMs > current / 1_000_000L && observed > current / 1_000_000L;
        if (inSession && eligible && proof.state == BluetoothConnectionEvidence.State.DISCONNECTED) {
            // A phone can already be away at remote start. Require the evaluator's normal
            // consecutive healthy disconnection reads and dwell even without an earlier connection.
            evaluator.adoptConnectionHistory(address);
        }
        return evaluator.observe(address, rssi, observed, connected, eligible && inSession, proof);
    }
}
