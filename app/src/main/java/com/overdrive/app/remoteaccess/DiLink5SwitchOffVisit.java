package com.overdrive.app.remoteaccess;

/** Per-phone switch-off evidence. Only a new connected reading can use the saved visit. */
public final class DiLink5SwitchOffVisit {
    private SwitchOffNearCarry near = new SwitchOffNearCarry();
    private String generation;
    private long revision, lastProof = -1;
    private boolean pending;

    /** Feed every accepted relay reading, including unknown radio state during shutdown. */
    public ProximityEvaluator.Snapshot observe(ProximityEvaluator evaluator, String address, Integer raw,
            long observed, int power, boolean parked, boolean unlockEligible, boolean connected,
            BluetoothConnectionEvidence proof, String mode, long settingsRevision) {
        if (mode == null || !mode.equals(generation) || revision != settingsRevision) {
            near = new SwitchOffNearCarry();
            generation = mode;
            revision = settingsRevision;
            lastProof = -1;
            pending = false;
        }
        // The relay supplies only healthy native proof in the committed mode.
        boolean fresh = proof != null && proof.modeGeneration.equals(mode)
                && proof.observedAtElapsedMs > lastProof;
        if (fresh) lastProof = proof.observedAtElapsedMs;
        boolean linked = fresh && connected && proof.state == BluetoothConnectionEvidence.State.CONNECTED;
        boolean visit = near.observe(fresh ? lastProof : observed, power, parked, linked, raw,
                evaluator.nearThreshold(), settingsRevision);
        // Expiry removes the credit for Near, not the fact that the phone was
        // present. A collector restart must not make it an absent roster member.
        if (power > 0 || power == 0 && !parked) pending = false;
        if (visit) pending = true;
        // Keep a radio gap from becoming an absence-based departure, even with the
        // optional Away-before-disconnect setting disabled.
        if (pending && !connected && !evaluator.requiresAwayBeforeDisconnect())
            proof = null;
        ProximityEvaluator.Snapshot result = evaluator.observeWithVisit(address, raw, observed,
                connected, unlockEligible, proof, visit && (linked || !connected));
        if (result.event == ProximityEvaluator.Event.DEPARTURE || linked && result.departureEligible) {
            near.evaluated(true);
            pending = false;
        }
        return result;
    }

    /** The roster must not treat a restarting phone as one that has never connected. */
    public boolean awaitingDeparture() {
        return pending;
    }
}
