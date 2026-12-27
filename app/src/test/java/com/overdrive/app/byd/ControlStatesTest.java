package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

public class ControlStatesTest {

    /** Raw values read from a Seal (DiLink 3) whose settings screen showed the states asserted here. */
    @Test
    public void decodesTheStatesTheCarsOwnScreenShows() throws Exception {
        Map<Integer, Integer> features = new HashMap<>();
        features.put(BydFeatureIds.ADAS_ELKA_SWITCH_STATE, 1);
        features.put(BydFeatureIds.ADAS_FCW_LEVEL_STATUS, 3);
        features.put(BydFeatureIds.ADAS_RTCA_SWITCH_STATE, 1);
        features.put(BydFeatureIds.ADAS_RTCB_SWITCH_STATE, 1);
        features.put(BydFeatureIds.ADAS_FCTA_SWITCH_STATUS, 0);
        features.put(BydFeatureIds.ADAS_FCTB_SWITCH_STATUS, 1);
        features.put(BydFeatureIds.ADAS_DOW_SWITCH_STATE, 1);
        features.put(BydFeatureIds.ADAS_RCW_SWITCH_STATE, 1);
        features.put(BydFeatureIds.ADAS_ISLC_SWITCH_STATUS, 1);
        Map<String, Integer> getters = new HashMap<>();
        getters.put("getAEBState", 1);
        getters.put("getBSDState", 1);
        getters.put("getSLAState", 1);
        JSONObject out = new JSONObject();

        ControlStates.putAdas(out, id -> features.getOrDefault(id, -1), name -> getters.getOrDefault(name, -1));

        for (String on : new String[] {"adas_elka", "adas_rcta", "adas_rctb", "adas_fctb", "adas_dow",
                "adas_rcw", "adas_islc", "adas_aeb", "adas_bsd", "adas_tsr"}) {
            assertEquals(on, 1, out.getInt(on));
        }
        assertEquals(0, out.getInt("adas_fcta"));
        assertEquals(3, out.getInt("adas_fcw"));
        assertFalse("not read, so not published", out.has("adas_tla"));
        assertFalse("not read, so not published", out.has("esp_state"));
    }

    @Test
    public void greyedOutAndSentinelValuesAreUnknown() {
        assertEquals(1, ControlStates.warningOnOff(2));
        for (int raw : new int[] {3, -1, -10011, 65535, -2147482648}) {
            assertEquals(ControlStates.UNKNOWN, ControlStates.warningOnOff(raw));
            assertEquals(ControlStates.UNKNOWN, ControlStates.onOff(raw));
            assertEquals(ControlStates.UNKNOWN, ControlStates.espOnOff(raw));
        }
        assertEquals(ControlStates.UNKNOWN, ControlStates.inRange(65535, 0, 3));
    }

    @Test
    public void espReadsInverted() {
        assertEquals(1, ControlStates.espOnOff(0));
        assertEquals(0, ControlStates.espOnOff(1));
    }

    @Test
    public void readingsThatDifferFromTheValuesWritten() {
        assertEquals(1, ControlStates.itacOnOff(0));
        assertEquals(0, ControlStates.itacOnOff(1));
        assertEquals(0, ControlStates.itacOnOff(2));
        assertEquals(ControlStates.UNKNOWN, ControlStates.itacOnOff(-1));
        assertEquals(1, ControlStates.rainOnOff(1));
        assertEquals(0, ControlStates.rainOnOff(2));
        assertEquals("not available", ControlStates.UNKNOWN, ControlStates.rainOnOff(0));
        assertEquals("comfort", ControlStates.brakeFeel(2));
        assertEquals("sport", ControlStates.brakeFeel(0));
        assertNull("not available", ControlStates.brakeFeel(3));
    }

    @Test
    public void selectsUseTheirOptionWords() {
        assertEquals("standard", ControlStates.option(0, "standard", "high"));
        assertEquals("high", ControlStates.option(2, "standard", "high"));
        assertNull(ControlStates.option(-1, "standard", "high"));
    }
}
