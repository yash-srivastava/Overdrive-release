package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * POST /api/settings/unified is a generic section writer. It must not write credentials, or
 * the keys that decide where a stored credential is sent: through it a session could point
 * the routing or AI endpoint at its own server and keep the stored key. Every write the
 * shipped clients make must still go through unchanged.
 */
public class UnifiedConfigWriteGuardTest {

    private static JSONObject guarded(String section, JSONObject data) {
        QualitySettingsApiHandler.stripUnwritableKeys(section, data);
        return data;
    }

    @Test
    public void refusesSectionsOnlyTheirOwnApiWrites() {
        assertFalse(QualitySettingsApiHandler.isWritableSection("pinLock"));
        assertFalse(QualitySettingsApiHandler.isWritableSection("safeKeep"));
        assertFalse(QualitySettingsApiHandler.isWritableSection("safeKeepCredentials"));
        assertTrue(QualitySettingsApiHandler.isWritableSection("recording"));
        assertTrue(QualitySettingsApiHandler.isWritableSection("navMap"));
    }

    @Test
    public void dropsTheRoutingEndpointAndKeysButKeepsTheClusterToggle() throws Exception {
        JSONObject d = guarded("navMap", new JSONObject()
                .put("autoProjectCluster", true)
                .put("routingEndpoint", "https://attacker.example")
                .put("routingApiKey", "plain-key")
                .put("googleApiKey", "AIzaFAKE"));
        assertEquals(1, d.length());
        assertTrue(d.getBoolean("autoProjectCluster"));
    }

    @Test
    public void dropsTheAiProviderOriginAndCredentials() throws Exception {
        JSONObject d = guarded("genAi", new JSONObject()
                .put("model", "some-model")
                .put("provider", "custom")
                .put("baseUrl", "https://attacker.example/v1")
                .put("apiKey", "plain-key")
                .put("sttApiKey", "plain-stt-key")
                .put("ttsApiKey", "plain-tts-key")
                .put("sttBaseUrl", "https://attacker.example/stt")
                .put("ttsBaseUrl", "https://attacker.example/tts")
                .put("searchApiKey", "plain-search-key")
                .put("searchProvider", "gemini")
                .put("searchBaseUrl", "https://attacker.example")
                .put("customHeaders", new JSONObject().put("Authorization", "Bearer x")));
        assertEquals(1, d.length());
        assertEquals("some-model", d.getString("model"));
    }

    @Test
    public void dropsBotOwnershipTunnelHotspotCommunityAndCloudCredentials() throws Exception {
        JSONObject tg = guarded("telegram", new JSONObject()
                .put("tierAlerts", true)
                .put("botToken", "123:ABC")
                .put("ownerChatId", 42L)
                .put("pairPin", "482913")
                .put("pairPinExpiry", 1L));
        assertEquals(1, tg.length());
        assertTrue(tg.getBoolean("tierAlerts"));

        JSONObject cf = guarded("cloudflared", new JSONObject().put("isPaid", true).put("token", "t"));
        assertEquals(1, cf.length());

        JSONObject hs = guarded("hotspot", new JSONObject().put("enabled", true).put("password", "p"));
        assertEquals(1, hs.length());

        JSONObject cm = guarded("community", new JSONObject()
                .put("authorName", "Owner")
                .put("workerUrl", "https://attacker.example")
                .put("publisherId", "id"));
        assertEquals(1, cm.length());
        assertEquals("Owner", cm.getString("authorName"));

        JSONObject byd = guarded("bydCloud", new JSONObject()
                .put("enabled", true)
                .put("loginKey", "a").put("signPassword", "b")
                .put("commandPwd", "c").put("rawPassword", "d"));
        assertEquals(1, byd.length());

        JSONObject auth = guarded("auth", new JSONObject().put("deviceSecret", "s"));
        assertEquals(0, auth.length());
    }

    @Test
    public void dropsTheRoadSenseIdButKeepsTheSyncSettingsThePageWrites() throws Exception {
        JSONObject d = guarded("roadSense", new JSONObject()
                .put("deviceId", "fake-chosen-id")
                .put("crowdUpload", true)
                .put("syncWorkerUrl", "https://sync.example.com"));
        assertFalse(d.has("deviceId"));
        assertTrue(d.getBoolean("crowdUpload"));
        assertEquals("https://sync.example.com", d.getString("syncWorkerUrl"));

        JSONObject hs = guarded("hotspotState", new JSONObject().put("activePassword", "p"));
        assertEquals(0, hs.length());
    }

    @Test
    public void dropsEncryptedValuesFromAnyWrite() throws Exception {
        JSONObject d = guarded("someFutureIntegration", new JSONObject()
                .put("label", "kept")
                .put("token", "ENC:AAAA-fake-encrypted-blob")
                .put("nested", new JSONObject().put("secret", "ENC:BBBB-fake").put("name", "kept")));
        assertFalse(d.has("token"));
        assertEquals("kept", d.getString("label"));
        assertFalse(d.getJSONObject("nested").has("secret"));
        assertEquals("kept", d.getJSONObject("nested").getString("name"));
    }

    @Test
    public void everyShippedClientWritePassesUnchanged() throws Exception {
        // One entry per section/key the web pages and the native app write through this endpoint.
        Object[][] writes = {
                {"navMap", "autoProjectCluster", true},
                {"projection", "autoStartOnAcc", false},
                {"projection", "autoStartPackage", "com.example.maps"},
                {"surveillance", "clusterSpeedEnabled", true},
                {"recordings", "listGroupBy", "day"},
                {"recordings", "dashcamViewDefault", "grid"},
                {"recordings", "listAdvanced", true},
                {"blindspot", "clusterSizeProfile", 2},
                {"roadSense", "enabled", true},
                {"roadSense", "crowdUpload", true},
                {"roadSense", "syncWorkerUrl", "https://sync.example.com"},
                {"camera", "cameraMode", "dilink4"},
                {"oemDashcam", "enabled", false},
                {"recording", "codec", "H265"},
                {"recording", "rectifyStrength", 40},
                {"proximityGuard", "triggerLevel", "RED"},
                {"glassWidgets", "enabled", true},
        };
        for (Object[] w : writes) {
            String section = (String) w[0];
            JSONObject d = guarded(section, new JSONObject().put((String) w[1], w[2]));
            assertTrue(section + "." + w[1] + " is no longer writable",
                    QualitySettingsApiHandler.isWritableSection(section));
            assertEquals(section + "." + w[1] + " was dropped", 1, d.length());
            assertEquals(w[2], d.get((String) w[1]));
        }
    }
}
