package com.overdrive.app.remoteaccess;

import static com.overdrive.app.remoteaccess.ProximityEvaluator.Event.DEPARTURE;
import static com.overdrive.app.remoteaccess.ProximityEvaluator.Event.NONE;
import static com.overdrive.app.remoteaccess.ProximityEvaluator.State.AWAY;
import static com.overdrive.app.remoteaccess.ProximityEvaluator.State.NEAR;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #2099: an unknown power reading pauses proximity evidence instead of clearing it. */
public class ProximityPowerPolicyTest {

    private static final String PHONE = "AA:BB:CC:DD:EE:01";

    @Test
    public void onlyConfirmedOffIsStrictlyEligible() {
        assertTrue(ProximityPowerPolicy.vehicleEligible(0, false, true));
        assertFalse(ProximityPowerPolicy.vehicleEligible(1, false, true));
        assertFalse(ProximityPowerPolicy.vehicleEligible(2, false, true));
        assertFalse("onOnly keeps revocation", ProximityPowerPolicy.vehicleEligible(0, true, true));
        assertFalse("keep-alive off keeps revocation",
                ProximityPowerPolicy.vehicleEligible(0, false, false));
        assertFalse(ProximityPowerPolicy.vehicleEligible(
                ProximityPowerPolicy.UNKNOWN_POWER, false, true));
    }

    @Test
    public void unknownPowerTracksEvidenceWithoutPermittingDispatch() {
        int unknown = ProximityPowerPolicy.UNKNOWN_POWER;
        assertTrue(ProximityPowerPolicy.tracksEvidence(unknown, false, true, false, 400));
        assertFalse("onOnly never tracks", ProximityPowerPolicy.tracksEvidence(unknown, true, true, false, 400));
        assertFalse("keep-alive off never tracks",
                ProximityPowerPolicy.tracksEvidence(unknown, false, false, false, 400));
        assertFalse("a gap after ON never tracks",
                ProximityPowerPolicy.tracksEvidence(unknown, false, true, false, -1));
        assertTrue(ProximityPowerPolicy.tracksEvidence(unknown, false, true, false, 15_000));
        assertFalse("a long gap still revokes",
                ProximityPowerPolicy.tracksEvidence(unknown, false, true, false, 15_001));
        assertFalse("a confirmed ON still revokes",
                ProximityPowerPolicy.tracksEvidence(1, false, true, false, -1));
        assertTrue("preconditioning unlock keeps its own allow-list",
                ProximityPowerPolicy.tracksEvidence(1, false, true, true, -1));
        assertFalse("no dispatch while power is unknown",
                ProximityPowerPolicy.permitsActionAttempt(unknown));
        assertTrue(ProximityPowerPolicy.permitsActionAttempt(0));
        assertTrue(ProximityPowerPolicy.permitsActionAttempt(1));
    }

    @Test
    public void departureEvidenceSurvivesUnknownPowerAndRevalidatesOnConfirmedOff() {
        ProximityEvaluator evaluator = new ProximityEvaluator(
                new ProximityEvaluator.Config(-12, -24, 1, 4_000, 5_000),
                true);
        // Establish a confirmed Near visit with the car off.
        for (long at = 0; at <= 4_000; at += 2_000) {
            evaluator.observe(PHONE, -8, at, true,
                    ProximityPowerPolicy.tracksEvidence(0, false, true, false, 0));
        }
        assertEquals(NEAR, evaluator.snapshot(4_100).state);

        // Walk away while the power reading briefly turns unknown. The old
        // behaviour passed eligible=false, which cleared the Near visit and
        // made the later confirmed OFF reading impossible to lock.
        boolean tracking = ProximityPowerPolicy.tracksEvidence(
                ProximityPowerPolicy.UNKNOWN_POWER, false, true, false, 400);
        assertTrue(tracking);
        ProximityEvaluator.Snapshot departure = null;
        for (long at = 6_000; at <= 10_000; at += 2_000) {
            departure = evaluator.observe(PHONE, -25, at, true, tracking);
            assertFalse("no action may be attempted on unknown power",
                    ProximityPowerPolicy.permitsActionAttempt(ProximityPowerPolicy.UNKNOWN_POWER));
        }
        assertEquals(AWAY, departure.state);
        assertEquals(DEPARTURE, departure.event);
        assertTrue(departure.lockCandidate);

        // Power returns confirmed OFF while the phone is still away: the next
        // observation is still a lock candidate for a fresh dispatch.
        ProximityEvaluator.Snapshot confirmedOff = evaluator.observe(PHONE, -25, 12_000, true, true);
        assertEquals(AWAY, confirmedOff.state);
        assertEquals(NONE, confirmedOff.event);
        assertTrue(confirmedOff.lockCandidate);
        assertTrue(confirmedOff.departureEligible);
    }

    @Test
    public void confirmedPowerOnStillClearsEvidenceAndPreventsALaterLock() {
        ProximityEvaluator evaluator = new ProximityEvaluator(
                new ProximityEvaluator.Config(-12, -24, 1, 4_000, 5_000), true);
        for (long at = 0; at <= 4_000; at += 2_000) {
            evaluator.observe(PHONE, -8, at, true,
                    ProximityPowerPolicy.tracksEvidence(0, false, true, false, 0));
        }
        boolean trackOn = ProximityPowerPolicy.tracksEvidence(1, false, true, false, -1);
        assertFalse(trackOn);
        ProximityEvaluator.Snapshot on = evaluator.observe(PHONE, -8, 6_000, true, trackOn);
        assertEquals(ProximityEvaluator.State.UNKNOWN, on.state);
        assertFalse(on.armed);
        assertFalse(on.lockCandidate);

        // Back to confirmed OFF without a fresh Near: weak readings alone are
        // not enough to create a departure lock.
        ProximityEvaluator.Snapshot first = evaluator.observe(PHONE, -25, 8_000, true, true);
        assertFalse(first.lockCandidate);
        ProximityEvaluator.Snapshot later = evaluator.observe(PHONE, -25, 12_000, true, true);
        assertFalse(later.lockCandidate);
    }

    @Test
    public void handlerWiringKeepsTrackingPausedAndRevalidatesPowerAtDispatch()
            throws Exception {
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        assertTrue(handler.contains("ProximityPowerPolicy\n                    .vehicleEligible(power, vehicleOnOnly, bluetoothKeepAlive)"));
        assertTrue(handler.contains("ProximityPowerPolicy\n                    .tracksEvidence(power, vehicleOnOnly, bluetoothKeepAlive,"));
        assertTrue(handler.contains("connected, trackingEligible, healthyNativeProof ? proof : null)"));
        assertTrue(handler.contains("connected, trackingEligible);"));
        assertTrue(handler.contains("ProximityPowerPolicy.permitsActionAttempt(relayPower)"));
        // The command guard still re-reads power immediately before dispatch.
        int performDecision = handler.indexOf("private static void performDecision(");
        int freshRead = handler.indexOf("int power = readVehiclePowerNow();", performDecision);
        int recheck = handler.indexOf("int recheckedPower = readVehiclePowerNow();", freshRead);
        assertTrue(freshRead > performDecision && recheck > freshRead);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path direct = current.resolve(relativePath);
            if (Files.isRegularFile(direct)) {
                return new String(Files.readAllBytes(direct), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
