package com.overdrive.app.remoteaccess;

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
                case Sealion7Preheat.GEAR: return gear;
                default: throw new AssertionError(id);
            }
        }
        public float speed() { return speed; }
        public long lastChange() { return lastProperty == Sealion7Preheat.BRAKE ? brakeAt : timestamp; }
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

    @Test public void observedDriverOrPostStartUnlockVetoesEvenAfterRelock() {
        long session = 10_000_000L;
        assertTrue(Sealion7Preheat.takeoverObserved(session, 0, 1));
        assertTrue(Sealion7Preheat.takeoverObserved(session, 10, Integer.MIN_VALUE));
        assertTrue(Sealion7Preheat.takeoverObserved(session, 12, 0));
        assertFalse(Sealion7Preheat.takeoverObserved(session, 9, Integer.MIN_VALUE));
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
            @Override public float speed() { state = 2; return 0; }
        }, 1));
        assertEquals(-1, Sealion7Preheat.session(new Car() {
            @Override public float speed() { timestamp++; return 0; }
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
