package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import org.json.JSONObject;
import org.junit.Test;

public class QualitySettingsCleanupTest {
    @Test
    public void unmatchedRoutesLeaveResponseUntouched() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertFalse(QualitySettingsApiHandler.handle("POST", "/api/settings/telegram-status", "{}", out));
        assertFalse(QualitySettingsApiHandler.handle("PUT", "/api/settings/quality", "{}", out));
        assertFalse(QualitySettingsApiHandler.handle("GET", "/api/settings/unknown", null, out));
        assertFalse(QualitySettingsApiHandler.handle("POST", "/api/settings/unknown", "{}", out));
        assertFalse(QualitySettingsApiHandler.handle("GET", "/api/settings/quality/", null, out));
        assertFalse(QualitySettingsApiHandler.handle("DELETE", "/api/settings/logging", null, out));
        assertEquals(0, out.size());
    }

    @Test
    public void legacyBitratesKeepReadAndWriteFallbacks() {
        assertEquals("ECONOMY", QualitySettingsApiHandler.legacyBitrateTier("LOW", ""));
        assertEquals("STANDARD", QualitySettingsApiHandler.legacyBitrateTier("MEDIUM", ""));
        assertEquals("HIGH", QualitySettingsApiHandler.legacyBitrateTier("HIGH", ""));
        assertEquals("", QualitySettingsApiHandler.legacyBitrateTier("UNKNOWN", ""));
        assertEquals("STANDARD", QualitySettingsApiHandler.legacyBitrateTier("UNKNOWN", "STANDARD"));
    }

    @Test
    public void sentryInheritsUnlessExplicitlyConfigured() throws Exception {
        JSONObject recording = new JSONObject().put("recordingLayout", "dashcam")
                .put("dashcamUseWindshield", true);
        JSONObject view = QualitySettingsApiHandler.layoutSettingsView(recording, new JSONObject(), 7);
        assertTrue(view.getBoolean("success"));
        assertEquals("dashcam", view.getString("layout"));
        assertTrue(view.getBoolean("dashcamUseWindshield"));
        assertTrue(view.getBoolean("windshieldAvailable"));
        assertEquals(7, view.getInt("windshieldCameraId"));

        JSONObject sentry = new JSONObject().put("recordingLayout", "standard").put("useWindshield", false);
        view = QualitySettingsApiHandler.layoutSettingsView(recording, sentry, 7);
        assertEquals("standard", view.getString("layout"));
        assertFalse(view.getBoolean("dashcamUseWindshield"));

        view = QualitySettingsApiHandler.layoutSettingsView(recording, null, -1);
        assertEquals("dashcam", view.getString("layout"));
        assertTrue(view.getBoolean("dashcamUseWindshield"));
        assertFalse(view.getBoolean("windshieldAvailable"));
        assertEquals(-1, view.getInt("windshieldCameraId"));
    }
}
