package com.overdrive.app.server;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

/** Validates the WebUI boundary for the native floating status-overlay preferences. */
public class StatusOverlaySettingsApiContractTest {

    @Test
    public void acceptsNativeVisibilityAndAppearanceValues() throws Exception {
        JSONObject update = new JSONObject()
                .put("cameraVisible", false)
                .put("replayVisible", true)
                .put("tripVisible", false)
                .put("chipOpacity", 75)
                .put("iconOpacity", 20)
                .put("iconSizeDp", 32);
        assertNull(QualitySettingsApiHandler.validateStatusOverlaySettings(update));
    }

    @Test
    public void rejectsUnknownKeysAndWrongTypes() throws Exception {
        assertNotNull(QualitySettingsApiHandler.validateStatusOverlaySettings(
                new JSONObject().put("enabled", true)));
        assertNotNull(QualitySettingsApiHandler.validateStatusOverlaySettings(
                new JSONObject().put("cameraVisible", "false")));
    }

    @Test
    public void rejectsOutOfRangeAndOffStepAppearanceValues() throws Exception {
        assertNotNull(QualitySettingsApiHandler.validateStatusOverlaySettings(
                new JSONObject().put("iconOpacity", 10)));
        assertNotNull(QualitySettingsApiHandler.validateStatusOverlaySettings(
                new JSONObject().put("chipOpacity", 74)));
        assertNotNull(QualitySettingsApiHandler.validateStatusOverlaySettings(
                new JSONObject().put("iconSizeDp", 31)));
    }
}
