package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** Validates the WebUI boundary for the opt-in new interface flags. */
public class AppearanceSettingsApiContractTest {

    @Test
    public void copiesRealBooleans() throws Exception {
        JSONObject app = new JSONObject();
        assertNull(QualitySettingsApiHandler.copyInterfaceFlags(
                new JSONObject().put("newInterface", true).put("advanced", false), app));
        assertEquals(Boolean.TRUE, app.get("newInterface"));
        assertEquals(Boolean.FALSE, app.get("advanced"));
    }

    @Test
    public void rejectsNonBooleans() throws Exception {
        JSONObject app = new JSONObject();
        assertNotNull(QualitySettingsApiHandler.copyInterfaceFlags(
                new JSONObject().put("newInterface", "true"), app));
        assertNotNull(QualitySettingsApiHandler.copyInterfaceFlags(
                new JSONObject().put("advanced", 1), app));
        assertNotNull(QualitySettingsApiHandler.copyInterfaceFlags(
                new JSONObject().put("advanced", JSONObject.NULL), app));
        assertFalse(app.has("newInterface"));
        assertFalse(app.has("advanced"));
    }

    @Test
    public void leavesOtherKeysAlone() throws Exception {
        JSONObject app = new JSONObject().put("theme", "light");
        assertNull(QualitySettingsApiHandler.copyInterfaceFlags(
                new JSONObject().put("advancedMode", true).put("material", "glass"), app));
        assertEquals(1, app.length());
        assertTrue(app.has("theme"));
        assertNull(QualitySettingsApiHandler.copyInterfaceFlags(new JSONObject(), app));
        assertEquals(1, app.length());
    }
}
