package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PoweredParkedVisitTest {
    private static final long STALE = 5000;
    private static final int[] CLOSED = {0, 0, 0, 0, 0, 0};
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private final java.util.List<String> log = new java.util.ArrayList<>();
    private PoweredParkedRelock relock = new PoweredParkedRelock(null, "boot-a", log::add);
    private PoweredParkedVisit visit = new PoweredParkedVisit(PHONE, relock);

    private void restore(java.io.File marker) {
        relock = new PoweredParkedRelock(marker, "boot-a", log::add);
        visit = new PoweredParkedVisit(PHONE, relock);
    }

    private static JSONObject cabin(long ms, boolean occupied, long seatMs) throws Exception {
        return new JSONObject().put("area", 1).put("occupied", occupied).put("seatNs", seatMs * 1000000)
                .put("parkNs", 9000000L).put("readMs", ms);
    }

    private long observe(JSONObject cabin, int[] doors, long edge, long ms) {
        return visit.observe(cabin, doors, edge, 1000000, true, ms, STALE);
    }

    private boolean lock(boolean locked, boolean unlocked, boolean changed, long readAt, long now) throws Exception {
        boolean result = visit.observeLock(locked, unlocked, changed, readAt, now, cabin(now, false, 2500), 1000000, STALE);
        relock.flush(this);
        return result;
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
        assertFalse(PoweredParkedCabin.knownNonParkGear(android.car.VehicleGear.GEAR_UNKNOWN));
        assertFalse(PoweredParkedCabin.knownNonParkGear(android.car.VehicleGear.GEAR_PARK));
        assertFalse(PoweredParkedCabin.knownNonParkGear(-1));
        assertTrue(PoweredParkedCabin.knownNonParkGear(android.car.VehicleGear.GEAR_REVERSE));
        assertTrue(PoweredParkedCabin.knownNonParkGear(android.car.VehicleGear.GEAR_DRIVE));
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
        assertTrue(visit.beginWrite(this, unlock, now, now));
        relock.flush(this);
        visit.confirmed(this, id, unlock, timedRelock, now);
        relock.flush(this);
        visit.discardUnconfirmedWrite(this); // confirmation job finished
    }

    private long returned() throws Exception {
        long id = exit();
        confirm(id, false, false, 3200);
        assertTrue(visit.permits(id, true, 3, 3300, STALE));
        assertTrue(visit.beginWrite(this, true, 3300, 3600));
        assertTrue(visit.owesRelock());
        assertFalse(lock(false, true, true, 3400, 3400)); // local write awaiting readback
        visit.confirmed(this, id, true, false, 3500);
        visit.discardUnconfirmedWrite(this);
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
        assertTrue(visit.beginWrite(this, true, 3200, 3500));
        int[] bootOpen = {0, 0, 0, 0, 0, 1};
        assertEquals(id, observe(cabin(4000, false, 2500), bootOpen, 4, 4000));
        visit.confirmed(this, id, true, false, 4100);
        visit.discardUnconfirmedWrite(this);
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

    @Test public void unknownClosureAndUnseenDoorCycleBothCancelTheTimerAndRetainTheAwayRelock() throws Exception {
        long id = returned();
        assertEquals(id, observe(cabin(6000, false, 2500), CLOSED, 5, 6000));
        assertFalse(visit.noEntryRelockDue(id, 5, 6500, STALE, 3000));
        assertEquals(id, observe(cabin(7000, false, 2500), new int[]{0,0,0,0,0,-1}, 5, 7000));
        assertFalse(visit.permits(id, false, 5, 7000, STALE));
        assertEquals(id, observe(cabin(8000, false, 2500), CLOSED, 5, 8000));
        assertTrue(visit.permits(id, false, 5, 8000, STALE));
        assertFalse(visit.noEntryRelockDue(id, 5, 8000, STALE, 1000));
    }

    @Test public void occupancyEndsTheDebtAndChangedVacancyInvalidatesOnlyTheOldDecision() throws Exception {
        long id = returned();
        assertEquals(0, observe(cabin(4000, true, 3900), CLOSED, 3, 4000));
        visit.reset("test_reset");
        id = returned();
        assertEquals(0, observe(cabin(4000, false, 3900), CLOSED, 3, 4000));
        assertTrue(visit.owesRelock());
        long resumed = observe(cabin(4200, false, 3900), CLOSED, 3, 4200);
        assertNotEquals(id, resumed);
        assertTrue(visit.permits(resumed, false, 3, 4200, STALE));
        assertFalse(visit.permits(resumed, true, 3, 4200, STALE));
        visit.endRelock("left_park");
        id = exit();
        assertTrue(visit.beginWrite(this, false, 3100, 3400));
        visit.discardUnconfirmedWrite(this);
        visit.confirmed(this, id, false, false, 3100);
        assertFalse(visit.permits(id, true, 3, 3100, STALE));
    }

    @Test public void ownerUnlockAfterOurConfirmedLockUsesTheSameGraceAndDoorRules() throws Exception {
        long id = exit();
        assertFalse(lock(false, true, true, 3010, 3010));
        confirm(id, false, false, 3100);
        assertFalse(lock(false, false, true, 0, 3200)); // unknown lock state
        assertTrue(lock(false, true, true, 3300, 3300)); // key, no return-unlock command
        assertEquals(id, observe(cabin(4400, false, 2500), CLOSED, 3, 4400));
        assertTrue(visit.noEntryRelockDue(id, 3, 4400, STALE, 1000));
        assertEquals(0, observe(cabin(4450, false, 2500), null, 4, 4450));
        id = observe(cabin(4490, false, 2500), CLOSED, 4, 4490);
        assertEquals(id, observe(cabin(4500, false, 2500), CLOSED, 4, 4500));
        assertFalse(visit.noEntryRelockDue(id, 4, 4500, STALE, 1000));
        assertTrue(visit.permits(id, false, 4, 4500, STALE));
    }

    @Test public void keyUnlockAfterARadioResetNeedsTheSameCabinAndCannotAuthorizeAnotherUnlock() throws Exception {
        long id = exit();
        confirm(id, false, false, 3100);
        visit.reset("missing_rssi");
        assertTrue(lock(false, true, true, 3300, 3300));
        long resumed = observe(cabin(3600, false, 2500), CLOSED, 3, 3600);
        assertTrue(visit.permits(resumed, false, 3, 3600, STALE));
        assertFalse(visit.permits(resumed, true, 3, 3600, STALE));
        confirm(resumed, false, false, 3700);
        assertFalse(visit.permits(resumed, true, 3, 3800, STALE));
        assertFalse(visit.observeLock(false, true, true, 4000, 4000, cabin(4000, false, 3900), 1000000, STALE));
        assertFalse(visit.owesRelock());
    }

    @Test public void refusedUnlockAndDaemonRestartRetainOnlyTheObligation() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("powered-visit");
        java.io.File marker = dir.resolve("owed").toFile();
        try {
            restore(marker);
            long id = exit();
            confirm(id, false, false, 3100);
            assertTrue(visit.beginWrite(this, true, 3300, 4300));
            assertFalse(visit.reservedReturn(this, id, 3, 3300, STALE));
            relock.flush(this);
            assertTrue(visit.reservedReturn(this, id, 3, 3300, STALE));
            assertFalse(visit.reservedReturn(this, id, 4, 3300, STALE));
            assertFalse(visit.reservedReturn(this, id, 3, 9000, STALE));
            assertTrue(marker.isFile());
            visit.discardUnconfirmedWrite(this);
            assertTrue(log.contains("reset=unconfirmed_write"));
            lock(true, false, false, 4000, 4000);
            lock(true, false, false, 4100, 4100);
            assertTrue(visit.owesRelock()); // locked samples can predate execution of the unlock
            restore(marker);
            assertTrue(log.contains("reset=daemon_restart"));
            assertFalse(new PoweredParkedVisit(PHONE, new PoweredParkedRelock(marker, "boot-b", log::add)).owesRelock());
            lock(true, false, false, 4150, 4150);
            lock(true, false, false, 4250, 4250);
            assertTrue(visit.owesRelock()); // restart before the original unlock lease expires
            assertEquals(0, observe(cabin(4900, false, 4800), CLOSED, 5, 4900));
            assertTrue(visit.owesRelock()); // a new cabin epoch through an observation gap cannot authorize a lock
            long resumed = observe(cabin(5000, false, 2500), CLOSED, 5, 5000);
            assertTrue(visit.permits(resumed, false, 5, 5000, STALE));
            assertFalse(visit.permits(resumed, true, 5, 5000, STALE));
            assertFalse(visit.noEntryRelockDue(resumed, 5, 5000, STALE, 100));
            lock(true, false, false, 5100, 5200);
            lock(true, false, false, 5100, 5300);
            assertTrue(visit.owesRelock());
            lock(true, false, false, 5400, 5400);
            assertTrue(marker.isFile()); // still the lock issued by this feature
            assertFalse(visit.owesRelock());
            restore(marker);
            assertTrue(lock(false, true, true, 6000, 6000)); // key after the refused unlock and a second restart
            resumed = observe(cabin(6100, false, 2500), CLOSED, 5, 6100);
            assertTrue(visit.permits(resumed, false, 5, 6100, STALE));
            assertFalse(visit.permits(resumed, true, 5, 6100, STALE));
            assertFalse(visit.noEntryRelockDue(resumed, 5, 6100, STALE, 0)); // doors while down were unknown
            lock(true, false, false, 6200, 6200);
            lock(true, false, false, 6300, 6300);
            assertFalse(visit.owesRelock());
            assertFalse(marker.exists()); // a lock after observing the key return ends this obligation
        } finally {
            java.nio.file.Files.deleteIfExists(marker.toPath());
            java.nio.file.Files.delete(dir);
        }
    }

    @Test public void revokedReservationCannotBePublishedOrReused() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("powered-visit");
        java.io.File marker = dir.resolve("owed").toFile();
        try {
            restore(marker);
            long id = exit();
            confirm(id, false, false, 3100);
            assertTrue(visit.beginWrite(this, true, 3300, 4300));
            synchronized (this) {
                try {
                    relock.flush(this);
                    fail("Saving under the phone state lock must fail");
                } catch (IllegalStateException expected) {
                    assertFalse(relock.reserved(this));
                }
                visit.endRelock("power_off");
            }
            relock.flush(this);
            assertFalse(marker.exists());
            assertFalse(visit.reservedReturn(this, id, 3, 3400, STALE));
            assertFalse(relock.reserved(this));
        } finally {
            java.nio.file.Files.deleteIfExists(marker.toPath());
            java.nio.file.Files.delete(dir);
        }
    }

    @Test public void confirmedDepartureLockSurvivesRestartBeforeAnyReturn() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("powered-visit");
        java.io.File marker = dir.resolve("owed").toFile();
        try {
            restore(marker);
            confirm(exit(), false, false, 3100);
            restore(marker);
            assertFalse(visit.owesRelock());
            long id = observe(cabin(4100, false, 2500), CLOSED, 3, 4100);
            assertFalse(visit.permits(id, true, 3, 4100, STALE));
            assertFalse(visit.beginWrite(this, true, 4100, 4300));
            assertTrue(lock(false, true, true, 4200, 4200));
            assertTrue(visit.owesRelock());
        } finally {
            java.nio.file.Files.deleteIfExists(marker.toPath());
            java.nio.file.Files.delete(dir);
        }
    }

    @Test public void expiredLeaseAndReplacedVisitCannotCloseAnUnlockAwaitingConfirmation() throws Exception {
        PoweredParkedRelock record = new PoweredParkedRelock(null, "boot-a", log::add);
        visit = new PoweredParkedVisit(PHONE, record);
        long oldId = exit();
        confirm(oldId, false, false, 3100);
        Object command = new Object();
        assertTrue(visit.beginWrite(command, true, 3200, 3400));
        PoweredParkedVisit issuer = visit;
        issuer.reset("missing_rssi");
        visit = new PoweredParkedVisit(PHONE, record); // settings/collector replaced the active phone
        long id = observe(cabin(4000, false, 2500), CLOSED, 3, 4000);
        lock(true, false, false, 4000, 4000);
        issuer.discardUnconfirmedWrite(new Object()); // unrelated job
        lock(true, false, false, 5000, 5000);
        assertTrue(visit.owesRelock());
        assertFalse(visit.permits(id, false, 3, 5000, STALE));
        issuer.confirmed(command, oldId, true, false, 5500);
        assertTrue(visit.owesRelock());
        lock(true, false, false, 5600, 5600);
        lock(true, false, false, 5700, 5700);
        assertTrue(visit.owesRelock());
        issuer.discardUnconfirmedWrite(command);
        assertTrue(visit.noEntryRelockDue(id, 3, 6000, STALE, 500));
        assertFalse(visit.permits(id, true, 3, 6000, STALE));
    }

    @Test public void lateConfirmationAfterPowerOffCannotMoveANewOwnersKeyReturnTimer() {
        PoweredParkedRelock record = new PoweredParkedRelock(null, "boot-a", log::add);
        Object oldCommand = new Object();
        record.ownedLock(PHONE, 3100, 3000, 3, 1, 9000000, 2500000000L, 1000000);
        assertTrue(record.beginUnlock(PHONE, oldCommand, 3200, 3, 3500));
        record.clear("power_off");
        String nextOwner = "AA:BB:CC:DD:EE:02";
        record.ownedLock(nextOwner, 9000, 8900, 8, 1, 8000000000L, 8500000000L, 7000000000L);
        assertTrue(record.keyReturn(nextOwner, 9200, 9200, 9200, 1, 8000000000L, 8500000000L, 7000000000L));
        record.confirmedUnlock(oldCommand, 10000);
        record.finishWrite(oldCommand);
        assertTrue(record.noEntryDue(10200, 1000));
    }

    @Test public void onlyConfirmedPowerOffOrANewerIgnitionEndsSupervisionAcrossACabinGap() throws Exception {
        PoweredParkedRelock record = new PoweredParkedRelock(null, "boot-a", log::add);
        visit = new PoweredParkedVisit(PHONE, record);
        returned();
        visit.reset("missing_rssi");
        visit.reset("missing_rssi");
        int count = log.size();
        visit.reset("doors_unavailable");
        visit.reset("doors_unavailable");
        assertEquals(1, java.util.Collections.frequency(log, "reset=missing_rssi"));
        assertEquals(count + 1, log.size());
        assertNull(record.ignitionEndReason(-1, null, 0, 24000));
        assertNull(record.ignitionEndReason(0, null, 0, 3200)); // read began before the return
        assertNull(record.ignitionEndReason(1, true, 1000000, 24000));
        assertEquals(0, visit.observe(cabin(24000, false, 21000), CLOSED, 3, 1000000, false, 24000, STALE));
        assertTrue(visit.owesRelock());
        assertNull(record.ignitionEndReason(1, null, 19000000000L, 24000)); // contradictory native READY signals
        assertNull(record.ignitionEndReason(1, false, 19000000000L, 24000)); // native and power reads disagree
        assertEquals("ignition_changed", record.ignitionEndReason(1, true, 19000000000L, 24000));
        String reason = record.ignitionEndReason(0, null, 0, 24000); // no cabin sample
        assertEquals("power_off", reason);
        visit.endRelock(reason);
        assertFalse(visit.owesRelock());
        assertNull(record.ignitionEndReason(0, null, 0, 25000));
    }

    @Test public void unlockCannotStartWhenTheObligationCannotBeSaved() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("powered-visit");
        java.nio.file.Path marker = dir.resolve("missing/owed");
        try {
            restore(marker.toFile());
            long id = exit();
            confirm(id, false, false, 3100);
            assertTrue(visit.beginWrite(this, true, 3300, 4300));
            relock.flush(this);
            assertFalse(relock.reserved(this));
            relock.cancelReservation(this);
            visit.discardUnconfirmedWrite(this);
            assertFalse(visit.owesRelock());
            java.nio.file.Files.createDirectory(marker.getParent()); // storage becomes writable again
            lock(true, false, false, 4400, 4400);
            visit = new PoweredParkedVisit(PHONE, new PoweredParkedRelock(marker.toFile(), "boot-a", log::add));
            assertTrue(lock(false, true, true, 4500, 4500));
        } finally {
            java.nio.file.Files.deleteIfExists(marker);
            java.nio.file.Files.deleteIfExists(marker.getParent());
            java.nio.file.Files.delete(dir);
        }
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
            visit.reset("test_reset");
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
