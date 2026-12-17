package com.overdrive.app.server;

import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;

import org.json.JSONObject;
import org.junit.Test;

import java.util.EnumSet;

import static com.overdrive.app.server.SurveillanceApiHandler.startupPatch;
import static org.junit.Assert.*;

public class StartupAssistSettingsTest {
    private static final EnumSet<Control> SLW = EnumSet.of(Control.SLW);

    @Test
    public void aStaleDialogCannotEnableTheOtherProfile() throws Exception {
        JSONObject on = new JSONObject().put("slw", true);
        assertNull(startupPatch(on, "parked", true, false, SLW));
        assertNull(startupPatch(on, "parked", false, true, SLW));
        assertNull(startupPatch(on, "sealion7", false, false, SLW));
        assertNull(startupPatch(on, "", false, false, SLW));
        assertEquals(true, startupPatch(on, "parked", false, false, SLW).get("assistOffSlwParked"));
        assertEquals(true, startupPatch(on, "d50f", false, true, SLW).get("assistOffSlw"));
        on.put("whileDriving", true);
        assertNull(startupPatch(on, "parked", false, false, SLW));
        assertNull(startupPatch(on, "d50f", false, true, SLW));
        assertEquals(true, startupPatch(on, "sealion7", true, false, SLW).get("assistOffWhileDriving"));
    }

    @Test
    public void rejectUnknownControlsAndInvalidValuesWithoutPartialWrites() throws Exception {
        JSONObject patch = new JSONObject().put("slw", "true");
        assertNull(startupPatch(patch, "parked", false, false, SLW));
        patch.put("slw", false);
        assertNull(startupPatch(patch, "parked", false, false, EnumSet.noneOf(Control.class)));
        patch.put("cpd", true);
        assertNull(startupPatch(patch, "parked", false, false, SLW));
        assertNull(startupPatch(patch, "d50f", false, true, SLW));
        EnumSet<Control> equipped = EnumSet.of(Control.SLW, Control.CPD, Control.LDA);
        patch.put("lda", true);
        assertEquals(true, startupPatch(patch, "parked", false, false, equipped).get("assistOffCpdParked"));
        assertEquals(true, startupPatch(patch, "parked", false, false, equipped).get("assistOffLdaParked"));
        assertEquals(false, startupPatch(patch, "parked", false, false, equipped).get("assistOffSlwParked"));
        patch.put("unsupported", false);
        assertNull(startupPatch(patch, "sealion7", true, false, SLW));
    }
}
