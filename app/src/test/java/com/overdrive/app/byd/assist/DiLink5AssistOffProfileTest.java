package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;

import org.json.JSONObject;
import org.junit.Test;

public class DiLink5AssistOffProfileTest {

    @Test
    public void defaultsAreAllOff() {
        DiLink5AssistOffProfile fromNull = DiLink5AssistOffProfile.fromVehicle(null);
        DiLink5AssistOffProfile fromEmpty = DiLink5AssistOffProfile.fromVehicle(new JSONObject());
        for (DiLink5AssistOffProfile p : new DiLink5AssistOffProfile[] {
                fromNull, fromEmpty, DiLink5AssistOffProfile.disabled()}) {
            assertFalse(p.anyEnabled());
            for (Control c : Control.values()) assertFalse(c.name(), p.isEnabled(c));
        }
    }

    @Test
    public void readsTheFiveVehicleKeysIndependently() throws Exception {
        JSONObject vehicle = new JSONObject()
                .put("modelId", "sealion7")
                .put(DiLink5AssistOffProfile.KEY_LDA, true)
                .put(DiLink5AssistOffProfile.KEY_DMS, true)
                .put(DiLink5AssistOffProfile.KEY_SLW, true);
        DiLink5AssistOffProfile p = DiLink5AssistOffProfile.fromVehicle(vehicle);
        assertTrue(p.anyEnabled());
        assertFalse(p.isEnabled(Control.CPD));
        assertTrue(p.isEnabled(Control.LDA));
        assertFalse(p.isEnabled(Control.ELKA));
        assertTrue(p.isEnabled(Control.DMS));
        assertTrue(p.isEnabled(Control.SLW));
        // Non-boolean junk never enables.
        JSONObject junk = new JSONObject()
                .put(DiLink5AssistOffProfile.KEY_CPD, "yes")
                .put(DiLink5AssistOffProfile.KEY_SLW, "yes");
        assertFalse(DiLink5AssistOffProfile.fromVehicle(junk).isEnabled(Control.CPD));
        assertFalse(DiLink5AssistOffProfile.fromVehicle(junk).isEnabled(Control.SLW));
    }

    @Test
    public void keysMatchTheConfigNamesSeededByUnifiedConfig() {
        assertEquals("assistOffCpd", DiLink5AssistOffProfile.keyFor(Control.CPD));
        assertEquals("assistOffLda", DiLink5AssistOffProfile.keyFor(Control.LDA));
        assertEquals("assistOffElka", DiLink5AssistOffProfile.keyFor(Control.ELKA));
        assertEquals("assistOffDms", DiLink5AssistOffProfile.keyFor(Control.DMS));
        assertEquals("assistOffSlw", DiLink5AssistOffProfile.keyFor(Control.SLW));
    }

    @Test
    public void toJsonUsesTheShortControlKeys() throws Exception {
        JSONObject json = new DiLink5AssistOffProfile(true, false, true, false, true).toJson();
        assertEquals(5, json.length());
        assertTrue(json.getBoolean("cpd"));
        assertFalse(json.getBoolean("lda"));
        assertTrue(json.getBoolean("elka"));
        assertFalse(json.getBoolean("dms"));
        assertTrue(json.getBoolean("slw"));
        // 4-arg constructor defaults SLW off.
        assertFalse(new DiLink5AssistOffProfile(true, true, true, true).isEnabled(Control.SLW));
    }

    @Test
    public void whileDrivingIsItsOwnDefaultOffKeyAndNotAControl() throws Exception {
        assertEquals("assistOffWhileDriving", DiLink5AssistOffProfile.KEY_WHILE_DRIVING);
        assertEquals("whileDriving", DiLink5AssistOffProfile.JSON_WHILE_DRIVING);
        assertFalse(DiLink5AssistOffProfile.whileDrivingFromVehicle(null));
        assertFalse(DiLink5AssistOffProfile.whileDrivingFromVehicle(new JSONObject()));
        assertFalse(DiLink5AssistOffProfile.whileDrivingFromVehicle(
                new JSONObject().put(DiLink5AssistOffProfile.KEY_WHILE_DRIVING, "yes")));
        JSONObject vehicle = new JSONObject().put(DiLink5AssistOffProfile.KEY_WHILE_DRIVING, true);
        assertTrue(DiLink5AssistOffProfile.whileDrivingFromVehicle(vehicle));
        // On its own it selects nothing to switch off, so no run is scheduled.
        DiLink5AssistOffProfile p = DiLink5AssistOffProfile.fromVehicle(vehicle);
        assertFalse(p.anyEnabled());
        assertEquals(5, p.toJson().length());
    }
}
