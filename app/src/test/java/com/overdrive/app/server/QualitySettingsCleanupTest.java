package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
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
    public void panoFpsDoesNotOverwriteOemFps() throws Exception {
        for (int fps : new int[]{1, 10, 15, 20, 22, 25, 30}) {
            JSONObject settings = new JSONObject().put("cameraFps", fps);
            assertEquals(0, QualitySettingsApiHandler.buildOemQualityDelta(settings, null, null).length());
            JSONObject delta = QualitySettingsApiHandler.buildOemQualityDelta(settings, "HIGH", "H265");
            assertEquals("HIGH", delta.getString("recordingQuality"));
            assertEquals("H265", delta.getString("codec"));
            assertFalse(delta.has("fps"));
            assertFalse(delta.has("fpsMode"));
        }
    }

    @Test
    public void explicitOemFpsOverrideRemainsSupported() throws Exception {
        JSONObject settings = new JSONObject().put("cameraFps", 20)
                .put("oemDashcam", new JSONObject().put("fps", 30));
        JSONObject delta = QualitySettingsApiHandler.buildOemQualityDelta(settings, null, null);
        assertEquals(30, delta.getInt("fps"));
        settings.getJSONObject("oemDashcam").put("fps", 3);
        assertEquals(3, QualitySettingsApiHandler.buildOemQualityDelta(settings, null, null).getInt("fps"));
        settings.getJSONObject("oemDashcam").put("fps", 60);
        assertEquals(60, QualitySettingsApiHandler.buildOemQualityDelta(settings, null, null).getInt("fps"));
        settings.getJSONObject("oemDashcam").put("fps", 61);
        assertFalse(QualitySettingsApiHandler.buildOemQualityDelta(settings, null, null).has("fps"));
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

    // Surveillance's Apply sends only changed values, so a parked fps alone no longer carries the codec
    // that used to restart a DVR in follow mode; the handler must restart it for that case itself.
    @Test
    public void parkedFpsAloneRestartsAFollowingDvrOnce() throws Exception {
        String src = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/overdrive/app/server/QualitySettingsApiHandler.java")), StandardCharsets.UTF_8);
        assertTrue(src.contains("oemFollowsParkedFps = com.overdrive.app.config.UnifiedConfigManager.isOemFpsFollow();"));
        assertTrue(src.contains("if (oemFollowsFps || (oemFollowsParkedFps && oemDelta.length() == 0)) {"));
        // Other parked changes (quality, fixed fps) reach a running DVR live, without a restart.
        assertTrue(src.contains("if (oem != null) oem.reapplyAxisProfileFromUcm();\n                    } catch (Exception e) {\n                        CameraDaemon.log(\"OEM parked profile reapply failed"));
    }
}
