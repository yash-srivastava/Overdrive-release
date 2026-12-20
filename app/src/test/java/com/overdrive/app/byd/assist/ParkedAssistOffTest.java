package com.overdrive.app.byd.assist;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;
import com.overdrive.app.byd.assist.DiLink5AssistOffStationaryReader.Reading;
import com.overdrive.app.monitor.GearMonitor;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.EnumSet;

import static com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control.*;
import static com.overdrive.app.byd.assist.ParkedAssistOff.Decision.*;
import static com.overdrive.app.byd.assist.ParkedAssistOff.State.*;
import static com.overdrive.app.byd.assist.ParkedAssistOff.*;
import static org.junit.Assert.*;

public class ParkedAssistOffTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void aRestartDoesNotRearmTheSameIgnition() throws Exception {
        File marker = new File(folder.getRoot(), "cycle");
        assertTrue(ParkedAssistOff.claim(marker, "boot1"));
        assertFalse(ParkedAssistOff.claim(marker, "boot1"));
        assertTrue(ParkedAssistOff.claim(marker, "boot2"));
        assertFalse(ParkedAssistOff.claim(marker, "boot2"));
        assertTrue(marker.delete());
        assertTrue(ParkedAssistOff.claim(marker, "boot2"));
    }

    private static final EnumSet<Control> SDK = EnumSet.of(SLW, LDA, CPD);

    @Test
    public void sharedSdkFieldsDoNotProveLaneOrChildSupport() throws Exception {
        for (String id : new String[]{"sealudmi", "seal", "seal-u", "atto3", "dolphin", "sealion7", ""}) {
            JSONObject car = new JSONObject().put("modelId", id).put("modelSource", "user");
            assertEquals(EnumSet.of(SLW), supported(car, false, false, EnumSet.allOf(Control.class)));
            assertTrue(supported(car, false, false, EnumSet.of(LDA, CPD)).isEmpty());
        }
        JSONObject car = new JSONObject().put("modelId", "seal-u-dmi");
        for (String source : new String[]{"", "auto", "legacy", "unset", "unknown"}) {
            car.put("modelSource", source);
            assertEquals(EnumSet.of(SLW), supported(car, false, false, SDK));
        }
        car.put("modelSource", "user");
        assertEquals(SDK, supported(car, false, false, EnumSet.allOf(Control.class)));
        assertEquals(EnumSet.of(LDA), supported(car, false, false, EnumSet.of(LDA)));
        assertEquals(EnumSet.of(SLW), supported(car, true, false, SDK));
        assertTrue(supported(car, false, true, SDK).isEmpty());
        assertTrue(supported(car, false, false, EnumSet.noneOf(Control.class)).isEmpty());
    }

    @Test
    public void eachSwitchRequiresItsOwnOptInEvenWithRestoredProfileSettings() throws Exception {
        JSONObject car = new JSONObject().put("assistOffWhileDriving", true);
        for (Control c : Control.values()) car.put(c.configKey(), true);
        for (Control selected : SDK) {
            assertFalse(optedIn(car, selected));
            car.put(key(selected), "true");
            assertFalse(optedIn(car, selected));
            car.put(key(selected), true);
            for (Control c : SDK) assertEquals(c == selected, optedIn(car, c));
            car.put(key(selected), false);
        }
        assertEquals("assistOffSlwParked", key(SLW));
        JSONObject parked = new JSONObject();
        for (Control c : SDK) parked.put(key(c), true);
        assertFalse(DiLink5AssistOffProfile.fromVehicle(parked).anyEnabled());
    }

    @Test
    public void dedicatedWorkersKeepTheirSwitches() throws Exception {
        JSONObject car = new JSONObject().put("modelId", "sealion7").put("modelSource", "user");
        assertTrue(supported(car, true, false, SDK).isEmpty());
        car.put("modelSource", "unset");
        assertEquals(EnumSet.of(SLW), supported(car, true, false, SDK));
        assertTrue(supported(car, true, true, SDK).isEmpty());
        assertTrue(supported(car, false, true, SDK).isEmpty());
        assertEquals(EnumSet.of(SLW, LDA), filterEquipment(EnumSet.copyOf(SDK), false));
        assertEquals(SDK, filterEquipment(EnumSet.copyOf(SDK), true));
        assertEquals(3, SDK.size());
    }

    @Test
    public void anExportedElkaPairAndSavedPreferenceCannotAuthorizeAnUnverifiedWrite() throws Exception {
        JSONObject car = new JSONObject().put("modelId", "seal-u-dmi").put("modelSource", "user")
                .put("assistOffElkaParked", true).put("assistOffElka", true);
        assertTrue(supported(car, false, false, EnumSet.of(ELKA)).isEmpty());
        for (int value = 0; value <= 3; value++) assertEquals(UNKNOWN, state(ELKA, value));
    }

    @Test
    public void switchDomainsAreIndependentAndDelayedChildDetectionIsPreserved() {
        assertEquals(UNKNOWN, state(LDA, 0));
        for (int mode = 1; mode <= 3; mode++) assertEquals(ON, state(LDA, mode));
        assertEquals(OFF, state(CPD, 2));
        assertEquals(ON, state(CPD, 1));
        assertEquals(DELAY, state(CPD, 3));
        assertEquals(UNKNOWN, state(CPD, 0));
        for (Control c : SDK) {
            for (int raw : new int[]{-1, 4, 65535, BydVehicleData.UNAVAILABLE}) {
                assertEquals(UNKNOWN, state(c, raw));
            }
        }
    }

    @Test
    public void onlyParkAtZeroPermitsARequest() {
        assertEquals(SEND, decide(new Reading(0, GearMonitor.GEAR_P)));
        for (double speed : new double[]{Double.NaN, -1, Double.NEGATIVE_INFINITY}) {
            assertEquals(WAIT, decide(new Reading(speed, GearMonitor.GEAR_P)));
        }
        assertEquals(WAIT, decide(new Reading(0, BydVehicleData.UNAVAILABLE)));
        assertEquals(WAIT, decide(new Reading(0, 0)));
        assertEquals(STOP, decide(new Reading(0.1, GearMonitor.GEAR_P)));
        assertEquals(STOP, decide(new Reading(5, BydVehicleData.UNAVAILABLE)));
        for (int gear = GearMonitor.GEAR_R; gear <= GearMonitor.GEAR_S; gear++) {
            assertEquals(STOP, decide(new Reading(0, gear)));
            assertEquals(STOP, decide(new Reading(Double.NaN, gear)));
        }
    }
}
