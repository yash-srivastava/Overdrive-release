package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PoweredParkedVisitTest {
    private static final long STALE = 5000;
    private static final int[] CLOSED = {0, 0, 0, 0, 0, 0};
    private final PoweredParkedVisit visit = new PoweredParkedVisit();

    private static JSONObject cabin(long ms, boolean occupied, long seatMs) throws Exception {
        return new JSONObject().put("area", 1).put("occupied", occupied).put("seatNs", seatMs * 1000000)
                .put("parkNs", 9000000L).put("readMs", ms);
    }

    private long observe(JSONObject cabin, int[] doors, long edge, long ms) {
        return visit.observe(cabin, doors, edge, 1000000, true, ms, STALE);
    }

    private long exit() throws Exception {
        assertEquals(0, observe(cabin(1000, true, 600), CLOSED, 1, 1000));
        assertEquals(0, observe(cabin(2000, true, 600), new int[]{1,0,0,0,0,0}, 2, 2000));
        long id = observe(cabin(3000, false, 2500), CLOSED, 3, 3000);
        assertTrue(id > 0);
        return id;
    }

    @Test public void onlyKnownOccupancyAndMatchingAvailablePropertyCanSupplyAReading() {
        int seat = android.car.VehiclePropertyIds.SEAT_OCCUPANCY;
        int info = android.car.VehiclePropertyIds.INFO_DRIVER_SEAT;
        assertTrue(PoweredParkedCabin.knownOccupancy(1));
        assertTrue(PoweredParkedCabin.knownOccupancy(2));
        for (int unknown : new int[]{0, -1, 3, 255}) assertFalse(PoweredParkedCabin.knownOccupancy(unknown));
        assertTrue(PoweredParkedCabin.propertyAvailable(info, 0, info, 0, 0, 0, 900));
        assertTrue(PoweredParkedCabin.propertyAvailable(seat, 4, seat, 4, 0, 800, 900));
        assertFalse(PoweredParkedCabin.propertyAvailable(seat, 4, seat, 1, 0, 800, 900));
        assertFalse(PoweredParkedCabin.propertyAvailable(seat, 4, seat, 4, 1, 800, 900));
        assertFalse(PoweredParkedCabin.propertyAvailable(seat, 4, info, 4, 0, 800, 900));
        assertFalse(PoweredParkedCabin.propertyAvailable(seat, 4, seat, 4, 0, 0, 900));
        assertFalse(PoweredParkedCabin.propertyAvailable(seat, 4, seat, 4, 0, 901, 900));
    }

    @Test public void writeScopeRoundTripsAndNeedsCurrentRealConsent() throws Exception {
        String key = RemoteAccessSettings.POWERED_PARKED;
        JSONObject defaults = RemoteAccessSettings.defaults();
        assertFalse(defaults.getBoolean(key));
        JSONObject settings = RemoteAccessSettings.merge(defaults, new JSONObject().put(key, true));
        assertTrue(RemoteAccessSettings.effective(settings).getBoolean(key));
        settings.put("enabled", true).put("dryRun", false).put("lockEnabled", true).put("revision", 2);
        DiLink5ProximityCommandGuard.Scope normal = new DiLink5ProximityCommandGuard.Scope(
                "00000000-0000-0000-0000-000000000001", "lock", "mode", 2, 4000);
        DiLink5ProximityCommandGuard.Scope powered = DiLink5ProximityCommandGuard.Scope.parse(
                normal.forPoweredParked().toJson().toString());
        assertTrue(powered.poweredParked());
        assertFalse(normal.poweredParked());
        assertTrue(DiLink5ProximityCommandGuard.locallyAllowed(powered, settings, 3000, true, true, false));
        settings.put(key, false);
        assertFalse(DiLink5ProximityCommandGuard.locallyAllowed(powered, settings, 3000, true, true, false));
        assertTrue(DiLink5ProximityCommandGuard.locallyAllowed(normal, settings, 3000, true, true, false));
    }

    @Test public void actualExitAndStrictPhoneDeparturePrecedeOwnedReturn() throws Exception {
        long id = exit();
        ProximityEvaluator evaluator = new ProximityEvaluator(new ProximityEvaluator.Config(
                -12, -24, 1500, 2000, STALE, 2000, 1000, ProximityEvaluator.UnlockTrigger.NEAR), true);
        String phone = "AA:BB:CC:DD:EE:01";
        for (long t = 3000; t <= 9000; t += 1000) {
            boolean connected = t < 7000;
            Integer rssi = connected ? Integer.valueOf(t <= 4000 ? -8 : -50) : null;
            BluetoothConnectionEvidence proof = BluetoothConnectionEvidence.parse(
                    BluetoothConnectionEvidenceTest.packet(connected ? "connected" : "disconnected", t));
            assertEquals(id, observe(cabin(t, false, 2500), CLOSED, 3, t));
            ProximityEvaluator.Snapshot s = evaluator.observe(phone, rssi, t, connected, true, proof);
            visit.signal(s);
            if (t <= 4000) assertFalse(visit.permits(id, true, 3, t, STALE));
            if (t < 9000) assertFalse(s.lockCandidate);
            else {
                assertTrue(s.lockCandidate);
                assertTrue(visit.permits(id, false, 3, t, STALE));
            }
        }
        assertFalse(visit.permits(id, true, 3, 9000, STALE));
        confirm(id, false, false, 9000);
        for (long t = 10000; t <= 11000; t += 1000) {
            assertEquals(id, observe(cabin(t, false, 2500), CLOSED, 3, t));
            ProximityEvaluator.Snapshot s = evaluator.observe(phone, -8, t, true, true,
                    BluetoothConnectionEvidence.parse(BluetoothConnectionEvidenceTest.packet("connected", t)));
            assertEquals(t == 11000, s.arrivalCandidate && visit.permits(id, true, 3, t, STALE));
        }
        confirm(id, true, false, 11000);
        assertFalse(visit.permits(id, true, 3, 11000, STALE));
    }

    private void confirm(long id, boolean unlock, boolean timedRelock, long now) {
        visit.beginWrite(this);
        visit.confirmed(this, id, unlock, timedRelock, now);
    }

    private long returned() throws Exception {
        long id = exit();
        confirm(id, false, false, 3200);
        assertTrue(visit.permits(id, true, 3, 3300, STALE));
        visit.beginWrite(this);
        assertFalse(visit.unexpectedLockState(false, true)); // local write awaiting readback
        visit.confirmed(this, id, true, false, 3500);
        return id;
    }

    @Test public void noEntryRelockUsesTheConfirmedUnlockTimeAndRequiresNewDepartureToRearm() throws Exception {
        long id = returned();
        for (long t = 4000; t <= 13500; t += 500L) {
            assertEquals(id, observe(cabin(t, false, 2500), CLOSED, 3, t));
            assertEquals(t >= 13500, visit.noEntryRelockDue(id, 3, t, STALE, 10000));
        }
        confirm(id, false, true, 13500);
        ProximityEvaluator evaluator = new ProximityEvaluator(new ProximityEvaluator.Config(
                -12, -24, 1500, 2000, STALE, 2000, 1000, ProximityEvaluator.UnlockTrigger.NEAR), true);
        for (long t = 14000; t <= 21000; t += 1000) {
            assertEquals(id, observe(cabin(t, false, 2500), CLOSED, 3, t));
            ProximityEvaluator.Snapshot signal = evaluator.observe("AA:BB:CC:DD:EE:01", t < 18000 ? -8 : -50,
                    t, true, true, BluetoothConnectionEvidence.parse(BluetoothConnectionEvidenceTest.packet("connected", t)));
            visit.signal(signal);
            assertEquals(signal.lockCandidate, visit.permits(id, true, 3, t, STALE));
        }
        assertTrue(visit.permits(id, true, 3, 21000, STALE));
    }

    @Test public void bootOpenedDuringReadbackAndClosedBetweenTicksCancelsTimeoutButAllowsAwayRelock() throws Exception {
        long id = exit();
        confirm(id, false, false, 3100);
        visit.beginWrite(this);
        int[] bootOpen = {0, 0, 0, 0, 0, 1};
        assertEquals(id, observe(cabin(4000, false, 2500), bootOpen, 4, 4000));
        visit.confirmed(this, id, true, false, 4100);
        assertFalse(visit.permits(id, false, 4, 4200, STALE));
        assertEquals(id, observe(cabin(4500, false, 2500), CLOSED, 5, 4500));
        for (long t = 5000; t <= 15000; t += 1000) {
            assertEquals(id, observe(cabin(t, false, 2500), CLOSED, 5, t));
            assertFalse(visit.noEntryRelockDue(id, 5, t, STALE, 10000));
            assertTrue(visit.permits(id, false, 5, t, STALE));
        }
        confirm(id, false, false, 15100);
        assertTrue(visit.permits(id, true, 5, 15200, STALE));
    }

    @Test public void unseenDoorCycleAndUnknownClosureHaveDifferentConsequences() throws Exception {
        long id = returned();
        assertEquals(id, observe(cabin(6000, false, 2500), CLOSED, 5, 6000));
        assertFalse(visit.noEntryRelockDue(id, 5, 6500, STALE, 3000));
        assertEquals(0, observe(cabin(7000, false, 2500), new int[]{0,0,0,0,0,-1}, 5, 7000));
        assertFalse(visit.permits(id, false, 5, 7000, STALE));
    }

    @Test public void occupiedOrChangedVacancyEndsTheReturnAndUnconfirmedWritesGrantNothing() throws Exception {
        long id = returned();
        assertEquals(0, observe(cabin(4000, true, 3900), CLOSED, 3, 4000));
        visit.reset();
        id = returned();
        assertEquals(0, observe(cabin(4000, false, 3900), CLOSED, 3, 4000));
        visit.reset();
        id = exit();
        visit.beginWrite(this);
        visit.discardUnconfirmedWrite(this);
        visit.confirmed(this, id, false, false, 3100);
        assertFalse(visit.permits(id, true, 3, 3100, STALE));
    }

    @Test public void onlyFreshPeerAbsencePredatingThisVisitOrAnActualDepartureCanPermitLock() throws Exception {
        exit(); // driver's occupied witness at t=1000
        assertTrue(visit.peerAllowsLock(true, -1, 2000, 3000));
        assertTrue(visit.peerAllowsLock(false, 750, 500, 3000));
        assertFalse(visit.peerAllowsLock(false, 2000, 500, 3000));
        assertTrue(visit.peerAllowsLock(false, 2000, 500, 2000 + MultiPhoneProximityPolicy.ABSENT_PHONE_GRACE_MS));
        assertFalse(visit.peerAllowsLock(false, 2000, 1500, 100000));
        assertFalse(visit.peerAllowsLock(false, -1, -1, 100000));
    }

    @Test public void poweredUnlockRequiresBothUnlockSwitchesAtTheLocalWrite() throws Exception {
        DiLink5ProximityCommandGuard.Scope normal = new DiLink5ProximityCommandGuard.Scope(
                "00000000-0000-0000-0000-000000000001", "unlock", "mode", 2, 4000);
        DiLink5ProximityCommandGuard.Scope powered = normal.forPoweredParked();
        JSONObject settings = RemoteAccessSettings.defaults().put("enabled", true).put("dryRun", false)
                .put("revision", 2).put("unlockEnabled", true).put(RemoteAccessSettings.POWERED_PARKED, true);
        assertFalse(DiLink5ProximityCommandGuard.locallyAllowed(powered, settings, 3000, true, true, false));
        assertTrue(DiLink5ProximityCommandGuard.locallyAllowed(normal, settings, 3000, true, true, false));
        settings.put(RemoteAccessSettings.POWERED_RETURN_UNLOCK, true);
        assertTrue(DiLink5ProximityCommandGuard.locallyAllowed(powered, settings, 3000, true, true, false));
        settings.put("unlockEnabled", false);
        assertFalse(DiLink5ProximityCommandGuard.locallyAllowed(powered, settings, 3000, true, true, false));
    }

    @Test public void unknownSeatRemoteWakeAndWrongDoorCannotWitnessExit() throws Exception {
        assertEquals(0, visit.observe(cabin(1000, true, 300), CLOSED, 1, 1, false, 1000, STALE));
        assertEquals(0, observe(cabin(1500, true, 300), new int[]{1,0,0,0,0,0}, 2, 1500));
        assertEquals(0, observe(cabin(2000, false, 1700), CLOSED, 3, 2000));
        assertEquals(0, observe(cabin(3000, true, 2900), CLOSED, 4, 3000));
        assertEquals(0, observe(cabin(3500, true, 2900), new int[]{0,1,0,0,0,0}, 5, 3500));
        assertEquals(0, observe(cabin(4000, false, 3700), CLOSED, 6, 4000));
        long id = exit();
        assertEquals(0, observe(cabin(4000, false, 2500).put("occupied", JSONObject.NULL), CLOSED, 3, 4000));
        assertFalse(visit.permits(id, false, 3, 4000, STALE));
    }

    @Test public void changedParkSeatDoorPowerSourceOrStaleSampleRevokesTheVisit() throws Exception {
        for (int reason = 0; reason < 7; reason++) {
            visit.reset();
            long id = exit();
            confirm(id, false, false, 3000);
            JSONObject sample = cabin(4000, false, 2500);
            if (reason == 0) sample.put("parkNs", 1000000000L);
            if (reason == 1) sample.put("seatNs", 3900000000L);
            if (reason == 2) sample.put("area", 4);
            if (reason == 3) sample.put("occupied", true);
            long now = reason == 4 ? 16000 : 4000;
            long edge = reason == 5 ? 4 : 3;
            long epoch = reason == 6 ? 2000000 : 1000000;
            assertEquals(0, visit.observe(sample, CLOSED, edge, epoch, false, now, STALE));
            assertFalse(visit.permits(id, true, edge, now, STALE));
        }
    }
}
