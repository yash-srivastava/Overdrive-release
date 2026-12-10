package com.overdrive.app.remoteaccess;

import com.overdrive.app.byd.CarSvcTelemetry;
import com.overdrive.app.byd.dilink5.DiLink5AdapterDynamics;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class Sealion7PreheatTest {
    private static class Car implements Sealion7Preheat.Properties {
        int state = 1, brake, gear = 1, ready = 1, evReady = 1, power = 3;
        float speed;
        long timestamp = 42, brakeAt = 39;
        int lastProperty;
        public int integer(int id) {
            lastProperty = id;
            switch (id) {
                case Sealion7Preheat.VEHICLE_STATE: return state;
                case Sealion7Preheat.POWER: return power;
                case Sealion7Preheat.READY: return ready;
                case Sealion7Preheat.EV_READY: return evReady;
                case Sealion7Preheat.BRAKE: return brake;
                default: throw new AssertionError(id);
            }
        }
        public String motionBlock() {
            return Sealion7Preheat.movementBlockReason(null,
                    new DiLink5AdapterDynamics.Sample(speed, gear, 0, brake, 10), 10);
        }
        public long lastChange() { return lastProperty == Sealion7Preheat.BRAKE ? brakeAt : timestamp; }
    }

    // Change-only values captured during locked remote seat heating, including an older brake release.
    private static final long REMOTE_EPOCH = 448902654748545L;
    private static String row(int count, int id, long at, int value) {
        return "event count:" + count + ", lastEvent:Property:0x" + Integer.toHexString(id)
                + ",status: 0,timestamp:" + at + ",zone:0x0,floatValues: [],int32Values: ["
                + value + "],int64Values: [],bytes: [],string:\n";
    }

    private static final String REMOTE_ROWS = row(107, Sealion7Preheat.VEHICLE_STATE, REMOTE_EPOCH, 1)
            + row(72, Sealion7Preheat.POWER, 448902286889014L, 3)
            + row(308, Sealion7Preheat.READY, 448902515277139L, 1)
            + row(68, Sealion7Preheat.EV_READY, 448903241215212L, 1)
            + row(2404, Sealion7Preheat.BRAKE, 448627747746254L, 0)
            + row(112, Sealion7Preheat.ANTI_THEFT, 448902286905889L, 0);

    private static Sealion7Preheat.Reader fromDump(String text, long sourceMs, long nowMs) {
        return new Sealion7Preheat.Reader(new CarSvcTelemetry.CachedDump(text, sourceMs, 80),
                nowMs * 1_000_000L) {
            @Override public String motionBlock() { return null; }
        };
    }

    @Test public void freshSnapshotKeepsRemoteEpochAndOlderReleasedBrake() {
        long now = 449000000L;
        Sealion7Preheat.Reader remote = fromDump(REMOTE_ROWS, now - 80, now);
        assertEquals(REMOTE_EPOCH, Sealion7Preheat.session(remote, 1));
        assertEquals(0, remote.integer(Sealion7Preheat.ANTI_THEFT));
        String state = row(107, Sealion7Preheat.VEHICLE_STATE, REMOTE_EPOCH, 1);
        assertEquals(Sealion7Preheat.DRIVER_TAKEOVER, Sealion7Preheat.session(fromDump(
                REMOTE_ROWS.replace(state, row(105, Sealion7Preheat.VEHICLE_STATE, 448622740178027L, 2)), now, now), 1));
        assertEquals(0, Sealion7Preheat.session(fromDump(REMOTE_ROWS.replace(state,
                row(106, Sealion7Preheat.VEHICLE_STATE, 448724093261061L, 0)), now, now), 1));
        assertEquals(-1, Sealion7Preheat.session(fromDump(REMOTE_ROWS.replace("448627747746254",
                Long.toString(REMOTE_EPOCH + 1)), now, now), 0));
        assertThrows(IllegalStateException.class, () -> fromDump(REMOTE_ROWS, now - CarSvcTelemetry.DUMP_TTL_MS - 1, now));
        assertThrows(IllegalStateException.class, () -> fromDump(REMOTE_ROWS, now + 1, now));
        assertThrows(IllegalStateException.class, () -> fromDump(REMOTE_ROWS + "Error dumping service info:", now, now));
    }

    @Test public void duplicateUnhealthyWrongAreaAndFutureOriginNeverRecoverOrdinaryOff() {
        long now = 449000000L;
        String state = row(107, Sealion7Preheat.VEHICLE_STATE, REMOTE_EPOCH, 1);
        for (String invalid : new String[]{state + state, state.replace("status: 0", "status: 2"),
                state.replace("zone:0x0", "zone:0x1"), state.replace("count:107", "count:0"),
                state.replace(Long.toString(REMOTE_EPOCH), Long.toString(now * 1_000_000L + 1))}) {
            assertThrows(IllegalStateException.class, () -> Sealion7Preheat.session(
                    fromDump(REMOTE_ROWS.replace(state, invalid), now, now), 0));
        }
        assertThrows(IllegalStateException.class, () -> Sealion7Preheat.session(
                fromDump(state, now, now), 0));
        assertEquals(Sealion7Preheat.INDEPENDENT_OFF, Sealion7Preheat.session(
                fromDump(REMOTE_ROWS.replace(state, ""), now, now), 0));
    }

    @Test public void onlyCollectorCanStartWithoutAdapterEvidence() {
        Car car = new Car() {
            @Override public String motionBlock() { return "adapter dynamics unavailable"; }
        };
        assertEquals(42, Sealion7Preheat.session(car, -1, false));
        assertEquals(-1, Sealion7Preheat.session(car, 0));
        car.brake = 1;
        assertEquals(-1, Sealion7Preheat.session(car, -1, false));
    }

    @Test public void latestExactSpeedParkAndBrakeCanResolveOnlyMissingGearOrSpeed() {
        DiLink5AdapterDynamics.Sample parked = new DiLink5AdapterDynamics.Sample(0, 1, 0, 0, 1000);
        for (String reason : new String[]{null, "speed_unknown", "gear_unknown"})
            assertNull(Sealion7Preheat.movementBlockReason(reason, parked, 1200));
        for (String reason : new String[]{"moving", "not_park", "state_unknown"})
            assertEquals(reason, Sealion7Preheat.movementBlockReason(reason, parked, 1200));
        assertNotNull(Sealion7Preheat.movementBlockReason(null, parked, 999));
        assertNotNull(Sealion7Preheat.movementBlockReason(null, parked, 2001));
        assertNotNull(Sealion7Preheat.movementBlockReason(null, null, 1200));
        for (DiLink5AdapterDynamics.Sample invalid : new DiLink5AdapterDynamics.Sample[]{
                new DiLink5AdapterDynamics.Sample(0.01, 1, 0, 0, 1000),
                new DiLink5AdapterDynamics.Sample(0, 2, 0, 0, 1000),
                new DiLink5AdapterDynamics.Sample(0, 1, 0, 1, 1000),
                new DiLink5AdapterDynamics.Sample(0, 1, 0, -1, 1000)})
            assertNotNull(Sealion7Preheat.movementBlockReason("speed_unknown", invalid, 1200));
    }

    @Test public void activePoweredVisitCannotUseRemoteOrUnknownOrigin() {
        for (boolean arriving : new boolean[]{true, false}) {
            assertTrue(Sealion7Preheat.permitsCandidate(1, Sealion7Preheat.DRIVER_TAKEOVER, arriving));
            assertTrue(Sealion7Preheat.permitsCandidate(1, 0, arriving));
            assertFalse(Sealion7Preheat.permitsCandidate(1, 42, arriving));
            assertFalse(Sealion7Preheat.permitsCandidate(1, -1, arriving));
            assertFalse(Sealion7Preheat.permitsCandidate(1, Sealion7Preheat.INDEPENDENT_OFF, arriving));
        }
    }

    @Test public void capturesOffRemoteEntryAndOffWithUnchangedReady() {
        Car car = new Car();
        car.state = 0;
        assertEquals(0, Sealion7Preheat.session(car, 1));
        car.state = 1;
        assertEquals(42, Sealion7Preheat.session(car, 1));
        car.state = 2;
        assertEquals(Sealion7Preheat.DRIVER_TAKEOVER, Sealion7Preheat.session(car, 1));
        car.state = 0;
        assertEquals(0, Sealion7Preheat.session(car, 1));
    }

    @Test public void remoteClimateWithReadyLowStillUsesTheUnlockOnlySession() {
        Car car = new Car();
        car.power = 1;
        car.ready = car.evReady = 0;
        assertEquals(42, Sealion7Preheat.session(car, 1));
        assertFalse(Sealion7Preheat.permitsCandidate(0, Sealion7Preheat.session(car, 1), false));
        car.evReady = 1;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.power = 3;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.state = 2;
        assertEquals(Sealion7Preheat.DRIVER_TAKEOVER, Sealion7Preheat.session(car, 1));
    }

    @Test public void poweredOriginRequiresOrdinaryOrDriverState() {
        Car car = new Car();
        assertFalse(Sealion7Preheat.permitsPoweredOrigin(Sealion7Preheat.session(car, 1)));
        car.brake = 1;
        assertFalse(Sealion7Preheat.permitsPoweredOrigin(Sealion7Preheat.session(car, 1)));
        car.state = 2;
        long takeover = Sealion7Preheat.session(car, 1);
        assertTrue(Sealion7Preheat.permitsPoweredOrigin(takeover));
        assertFalse(Sealion7Preheat.ordinaryOffSession(takeover));
        assertFalse(Sealion7Preheat.permitsCandidate(0, takeover, true));
        car.timestamp = 0;
        assertFalse(Sealion7Preheat.permitsPoweredOrigin(Sealion7Preheat.session(car, 1)));
        car.timestamp = 42;
        car.state = 3;
        assertFalse(Sealion7Preheat.permitsPoweredOrigin(Sealion7Preheat.session(car, 1)));
        car.state = 0;
        assertTrue(Sealion7Preheat.permitsPoweredOrigin(Sealion7Preheat.session(car, 1)));
        long off = Sealion7Preheat.INDEPENDENT_OFF;
        assertFalse(Sealion7Preheat.permitsPoweredOrigin(off));
        assertTrue(Sealion7Preheat.phoneEligible(0, off, false, null, false));
        assertFalse(Sealion7Preheat.phoneEligible(1, off, true, null, true));
    }

    @Test public void beltTransitionDuringLockedRemoteHeatingDoesNotEstablishTakeover() {
        int beltProperty = 0x21404800;
        for (int belt = 0; belt <= 1; belt++) {
            long beltAt = REMOTE_EPOCH + (belt == 0 ? 1L : 73L) * 1_000_000_000L;
            long nowMs = beltAt / 1_000_000L + 10;
            Sealion7Preheat.Reader snapshot = fromDump(REMOTE_ROWS + row(143 + belt, beltProperty,
                    beltAt, belt), nowMs, nowMs);
            long session = Sealion7Preheat.session(snapshot, 1);
            assertEquals(REMOTE_EPOCH, session);
            assertNull(Sealion7Preheat.takeoverReason(session, 0, 0, false));
        }
    }

    @Test public void entryEvidenceSurvivesRelockOrDoorClosureUntilANewRemoteSession() {
        long session = 10_400_000L;
        assertNull(Sealion7Preheat.takeoverReason(session, 9, 9, false));
        assertEquals("unlock observed since remote start", Sealion7Preheat.takeoverReason(session, 10, 0, false));
        assertEquals("cabin door opened since remote start", Sealion7Preheat.takeoverReason(session, 0, 12, false));
        assertEquals("driver belt reminder active", Sealion7Preheat.takeoverReason(session, 0, 0, true));
        assertNull(Sealion7Preheat.takeoverReason(13_000_000L, 10, 12, false));
    }

    @Test public void ambiguousMotionOrTakeoverRevokes() {
        Car car = new Car();
        for (float speed : new float[]{Float.NaN, -1, 0.01f, 1}) {
            car.speed = speed;
            assertEquals(-1, Sealion7Preheat.session(car, 1));
        }
        car.speed = 0;
        car.gear = 3;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.gear = 1;
        car.brake = 1;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.brake = 0;
        car.brakeAt = 43;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.brakeAt = 39;
        car.ready = -1;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        car.ready = 1;
        car.timestamp = 0;
        assertEquals(-1, Sealion7Preheat.session(car, 1));
        assertEquals(-1, Sealion7Preheat.session(new Car() {
            @Override public String motionBlock() { state = 2; return null; }
        }, 1));
        assertEquals(-1, Sealion7Preheat.session(new Car() {
            @Override public String motionBlock() { timestamp++; return null; }
        }, 1));
    }

    @Test public void poweredSessionPermitsOnlyStableNativePhoneArrival() throws Exception {
        Car car = new Car();
        long session = Sealion7Preheat.session(car, 1);
        boolean eligible = Sealion7Preheat.phoneEligible(1, session, true, null, true);
        assertTrue(eligible);
        assertFalse(Sealion7Preheat.phoneEligible(-1, session, true, null, true));
        assertFalse(Sealion7Preheat.permitsCandidate(0, session, false));
        assertFalse(Sealion7Preheat.phoneEligible(1, session, false, null, true));
        assertFalse(Sealion7Preheat.phoneEligible(1, session, true, "moving", true));
        assertFalse(Sealion7Preheat.phoneEligible(1, session, true, null, false));
        assertFalse(Sealion7Preheat.phoneEligible(1, 0, true, null, true));
        assertTrue(Sealion7Preheat.phoneEligible(0, 0, false, null, false));
        car.state = 2;
        assertFalse(Sealion7Preheat.phoneEligible(0, Sealion7Preheat.session(car, 1), true, null, true));
    }

    @Test public void nonRemoteStatesPreserveOrdinaryActionsOnlyWithConfirmedOff() {
        Car car = new Car();
        for (int state : new int[]{0, 2, 3, -1}) {
            car.state = state;
            long off = Sealion7Preheat.session(car, 0);
            assertTrue(Sealion7Preheat.ordinaryOffSession(off));
            assertTrue(Sealion7Preheat.permitsCandidate(0, off, false));
            assertTrue(Sealion7Preheat.permitsCandidate(0, off, true));
            assertTrue(Sealion7Preheat.phoneEligible(0, off, false, null, false));
            assertFalse(Sealion7Preheat.phoneEligible(-1, Sealion7Preheat.session(car, -1), false, null, false));
        }
        car.state = 1;
        car.brake = 1;
        assertFalse(Sealion7Preheat.ordinaryOffSession(Sealion7Preheat.session(car, 0)));
    }

    @Test public void allSixClosuresMustBeKnownAndShut() {
        assertFalse(Sealion7Preheat.closed(null));
        assertFalse(Sealion7Preheat.closed(new int[5]));
        int[] doors = new int[6];
        assertTrue(Sealion7Preheat.closed(doors));
        for (int i = 0; i < doors.length; i++) {
            doors[i] = -1;
            assertFalse(Sealion7Preheat.closed(doors));
            doors[i] = 1;
            assertFalse(Sealion7Preheat.closed(doors));
            doors[i] = 0;
        }
    }

    @Test public void everyGenuineGrantRequiredAndCloudTargetMustMatch() {
        assertTrue(Sealion7Preheat.hasDoorGrants(p -> true));
        for (String missing : new String[]{"COMMON", "GET", "SET"})
            assertFalse(Sealion7Preheat.hasDoorGrants(p -> !p.endsWith("_" + missing)));
        String local = "TEST1234567891234";
        assertTrue(Sealion7Preheat.sameVin(local, local));
        assertFalse(Sealion7Preheat.sameVin(local, "TEST1234567891235"));
        assertFalse(Sealion7Preheat.sameVin(null, local));
        assertFalse(Sealion7Preheat.sameVin("", ""));
        assertFalse(Sealion7Preheat.sameVin("00000000000000000", "00000000000000000"));
    }

    @Test public void cloudRequiresSavedConsentVerifiedAccountAndActualMatchingTarget() throws Exception {
        String local = "TEST1234567891234", other = "TEST1234567891235";
        JSONObject saved = new JSONObject();
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put("cloudFallback", false);
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put("cloudFallback", true);
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put(Sealion7Preheat.CLOUD_SETTING, "true");
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put(Sealion7Preheat.CLOUD_SETTING, true);
        saved.put("cloudFallback", false);
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put("cloudFallback", true).put("confirmWithVehicle", false).put("advancedMode", false)
                .put("phones", new org.json.JSONArray());
        assertNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put("advancedMode", true);
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
        saved.put("confirmWithVehicle", true);
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, false, local, local, () -> local));
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, other, other, () -> local));
        assertNotNull(Sealion7Preheat.cloudBlockReason(saved, true, local, other, () -> local));
        assertNull(Sealion7Preheat.cloudBlockReason(saved, true, local, local, () -> local));
    }

    @Test public void choiceDefaultsOffAndRoundTripsIndependently() throws Exception {
        JSONObject defaults = RemoteAccessSettings.defaults();
        assertFalse(defaults.optBoolean(Sealion7Preheat.SETTING));
        JSONObject chosen = RemoteAccessSettings.merge(defaults, new JSONObject()
                .put(Sealion7Preheat.SETTING, true).put("lockEnabled", false).put("cloudFallback", false));
        assertTrue(chosen.getBoolean(Sealion7Preheat.SETTING));
        assertFalse(chosen.getBoolean("lockEnabled"));
        assertFalse(RemoteAccessSettings.cloudFallback(chosen));
    }

    @Test public void onlyUnlockCanCarryPreheatAuthorityAcrossBridge() throws Exception {
        String token = "12345678-1234-1234-1234-123456789abc";
        DiLink5ProximityCommandGuard.Scope normal =
                new DiLink5ProximityCommandGuard.Scope(token, "unlock", "mode", 1, 20);
        assertFalse(DiLink5ProximityCommandGuard.Scope.parse(normal.toJson().toString()).preheat);
        JSONObject request = normal.forPreheatUnlock().toJson();
        assertTrue(DiLink5ProximityCommandGuard.Scope.parse(request.toString()).preheat);
        request.put("action", "lock");
        assertThrows(IllegalArgumentException.class,
                () -> DiLink5ProximityCommandGuard.Scope.parse(request.toString()));
    }
}
