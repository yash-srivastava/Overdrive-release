package com.overdrive.app.byd.assist;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.assist.DiLink5AssistOffStationaryReader.Reading;
import com.overdrive.app.monitor.GearMonitor;

import org.json.JSONObject;
import org.junit.Test;

import static com.overdrive.app.byd.assist.ParkedAssistOff.Decision.SEND;
import static com.overdrive.app.byd.assist.ParkedAssistOff.Decision.STOP;
import static com.overdrive.app.byd.assist.ParkedAssistOff.Decision.WAIT;
import static com.overdrive.app.byd.assist.ParkedAssistOff.decide;
import static org.junit.Assert.*;

public class ParkedAssistOffTest {
    private static final Reading PARKED = new Reading(0, GearMonitor.GEAR_P);

    @Test
    public void otherCarsNeedTheirOwnOptInEvenWithRestoredProfileSettings() throws Exception {
        for (String id : new String[]{"sealudmi", "seal", "atto3", "dolphin", ""}) {
            JSONObject car = new JSONObject().put("modelId", id).put("modelSource", "user")
                    .put("assistOffSlw", true).put("assistOffWhileDriving", true);
            for (boolean di5 : new boolean[]{false, true}) {
                String key = ParkedAssistOff.preferenceKey(car, di5, false);
                assertEquals(ParkedAssistOff.KEY, key);
                assertFalse(ParkedAssistOff.optedIn(car, di5, false));
                car.put(key, true);
                assertTrue(ParkedAssistOff.optedIn(car, di5, false));
                car.put(key, false);
                assertFalse(ParkedAssistOff.optedIn(car, di5, false));
            }
        }
    }

    @Test
    public void dedicatedProfilesRetainOwnershipAndTheirExistingSlwPreference() throws Exception {
        JSONObject car = new JSONObject().put("modelId", "sealion7").put("modelSource", "user")
                .put(ParkedAssistOff.KEY, true);
        assertEquals(DiLink5AssistOffProfile.KEY_SLW, ParkedAssistOff.preferenceKey(car, true, false));
        assertFalse(ParkedAssistOff.optedIn(car, true, false));
        assertFalse(DiLink5AssistOffProfile.fromVehicle(car).anyEnabled());
        assertTrue(ParkedAssistOff.optedIn(car, false, false));
        car.put("modelSource", "unset");
        assertTrue(ParkedAssistOff.optedIn(car, true, false));
        for (boolean di5 : new boolean[]{false, true}) {
            assertEquals(DiLink5AssistOffProfile.KEY_SLW, ParkedAssistOff.preferenceKey(car, di5, true));
            assertFalse(ParkedAssistOff.optedIn(car, di5, true));
        }
    }

    @Test
    public void onlyAnActiveWarningInParkAtZeroCanBeChanged() {
        assertEquals(SEND, decide(PARKED, true));
        assertEquals(STOP, decide(PARKED, false));
        assertEquals(WAIT, decide(PARKED, null));
        for (double speed : new double[]{Double.NaN, -1, Double.NEGATIVE_INFINITY}) {
            assertEquals(WAIT, decide(new Reading(speed, GearMonitor.GEAR_P), true));
        }
        assertEquals(WAIT, decide(new Reading(0, BydVehicleData.UNAVAILABLE), true));
        assertEquals(WAIT, decide(new Reading(0, 0), true));
    }

    @Test
    public void motionOrLeavingParkEndsStartupEvenWhileWaitingForSlw() {
        for (Boolean slw : new Boolean[]{null, true, false}) {
            assertEquals(STOP, decide(new Reading(0.1, GearMonitor.GEAR_P), slw));
            assertEquals(STOP, decide(new Reading(5, BydVehicleData.UNAVAILABLE), slw));
            for (int gear = GearMonitor.GEAR_R; gear <= GearMonitor.GEAR_S; gear++) {
                assertEquals(STOP, decide(new Reading(0, gear), slw));
                assertEquals(STOP, decide(new Reading(Double.NaN, gear), slw));
            }
        }
    }
}
