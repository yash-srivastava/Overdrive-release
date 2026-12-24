package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Iterator;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * GET /api/settings/unified must not carry credentials off the car. These check
 * {@link QualitySettingsApiHandler#redactSecrets(JSONObject)} strips every secret
 * exposed through that endpoint while keeping the non-secret fields the web UI reads.
 */
public class UnifiedConfigRedactionTest {

    private static JSONObject sampleConfig() throws Exception {
        JSONObject c = new JSONObject();

        JSONObject auth = new JSONObject();
        auth.put("deviceSecret", "SECRET-login-code");
        auth.put("handedOff", true);
        c.put("auth", auth);

        JSONObject bydCloud = new JSONObject();
        bydCloud.put("enabled", true);
        bydCloud.put("username", "owner@example.com");
        bydCloud.put("vin", "LXXTESTVIN0000000");
        bydCloud.put("loginKey", "fakeLoginKeyValue");
        bydCloud.put("signPassword", "fakeSignPasswordValue");
        bydCloud.put("commandPwd", "fakeCommandPwdValue");
        bydCloud.put("rawPassword", "ENC:AAAA-fake-encrypted-blob");
        c.put("bydCloud", bydCloud);

        JSONObject telegram = new JSONObject();
        telegram.put("botToken", "ENC:BBBB-fake-encrypted-blob");
        telegram.put("sendStartPing", true);
        c.put("telegram", telegram);

        JSONObject navMap = new JSONObject();
        navMap.put("enabled", true);
        navMap.put("routingEndpoint", "https://valhalla.example.com");
        navMap.put("autoProjectCluster", true);
        navMap.put("routingApiKey", "ENC:CCCC-fake-encrypted-blob");
        c.put("navMap", navMap);

        JSONObject genAi = new JSONObject();
        genAi.put("provider", "openai");
        genAi.put("model", "gpt-4o-mini");
        genAi.put("apiKey", "ENC:DDDD-fake-encrypted-blob");
        genAi.put("sttApiKey", "ENC:DDDD-stt-fake-encrypted-blob");
        genAi.put("ttsApiKey", "ENC:DDDD-tts-fake-encrypted-blob");
        genAi.put("searchProvider", "gemini");
        genAi.put("searchApiKey", "ENC:DDDD-search-fake-encrypted-blob");
        c.put("genAi", genAi);

        JSONObject pinLock = new JSONObject();
        pinLock.put("enabled", true);
        pinLock.put("salt", "deadbeef");
        pinLock.put("hash", "cafefeed");
        c.put("pinLock", pinLock);

        JSONObject safeKeep = new JSONObject();
        safeKeep.put("dest-1", "ENC:EEEE-fake-credential-blob");
        c.put("safeKeepCredentials", safeKeep);

        JSONObject recording = new JSONObject();
        recording.put("codec", "h264");
        c.put("recording", recording);

        // Secrets in sections the first list missed. Plaintext values stand in for
        // legacy (pre-encryption) data, which an ENC: sweep alone would not catch.
        navMap.put("googleApiKey", "AIzaFAKE-legacy-plaintext-maps-key");
        JSONObject headers = new JSONObject();
        headers.put("Authorization", "ENC:FFFF-fake-encrypted-blob");
        genAi.put("customHeaders", headers);
        telegram.put("pairPin", "482913");
        telegram.put("pairPinExpiry", 1765400000000L);

        JSONObject cloudflared = new JSONObject();
        cloudflared.put("isPaid", true);
        cloudflared.put("token", "eyJhIjoiFAKE-legacy-plaintext-tunnel-token");
        c.put("cloudflared", cloudflared);

        JSONObject hotspot = new JSONObject();
        hotspot.put("enabled", true);
        hotspot.put("ssid", "OverDrive-AP");
        hotspot.put("password", "plaintext-hotspot-pass");
        c.put("hotspot", hotspot);

        JSONObject community = new JSONObject();
        community.put("authorName", "Owner");
        community.put("publisherId", "00000000-fake-ownership-key");
        c.put("community", community);

        return c;
    }

    /** Fails if any string at any depth (objects and arrays) is still ENC: ciphertext. */
    private static void assertNoCiphertext(String path, Object node) {
        if (node instanceof String) {
            assertFalse(path + " still holds ciphertext", ((String) node).startsWith("ENC:"));
        } else if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                assertNoCiphertext(path + "." + k, o.opt(k));
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) assertNoCiphertext(path + "[" + i + "]", a.opt(i));
        }
    }

    @Test
    public void stripsTunnelMapsAiPairingHotspotAndOwnershipSecrets() throws Exception {
        JSONObject c = sampleConfig();
        QualitySettingsApiHandler.redactSecrets(c);

        assertFalse("cloudflared tunnel token leaked", c.getJSONObject("cloudflared").has("token"));
        assertFalse("google maps key leaked", c.getJSONObject("navMap").has("googleApiKey"));
        assertFalse("genAi custom headers leaked", c.getJSONObject("genAi").has("customHeaders"));
        assertFalse("telegram pairing pin leaked", c.getJSONObject("telegram").has("pairPin"));
        assertFalse(c.getJSONObject("telegram").has("pairPinExpiry"));
        assertFalse("hotspot password leaked", c.getJSONObject("hotspot").has("password"));
        assertFalse("community ownership key leaked", c.getJSONObject("community").has("publisherId"));
        assertNoCiphertext("config", c);

        // Their non-secret siblings stay.
        assertTrue(c.getJSONObject("cloudflared").getBoolean("isPaid"));
        assertEquals("OverDrive-AP", c.getJSONObject("hotspot").getString("ssid"));
        assertEquals("Owner", c.getJSONObject("community").getString("authorName"));
    }

    @Test
    public void dropsTheSafeKeepSection() throws Exception {
        // Destination servers and webhook URLs (often bearer URLs themselves) are read and
        // written only through /api/safekeep, which masks credentials.
        JSONObject c = sampleConfig();
        JSONObject safeKeep = new JSONObject();
        safeKeep.put("enabled", true);
        safeKeep.put("webhooks", new JSONArray().put(new JSONObject()
                .put("url", "https://hooks.example.com/services/FAKE/BEARER/URL")));
        c.put("safeKeep", safeKeep);

        QualitySettingsApiHandler.redactSecrets(c);

        assertFalse("safeKeep section leaked", c.has("safeKeep"));
    }

    @Test
    public void dropsTheRoadSenseIdThatSeedsTheCommunityOwnershipKey() throws Exception {
        JSONObject c = new JSONObject();
        c.put("roadSense", new JSONObject()
                .put("deviceId", "fake-rotating-device-id")
                .put("crowdUpload", false)
                .put("syncWorkerUrl", "https://sync.example.com"));

        QualitySettingsApiHandler.redactSecrets(c);

        JSONObject rs = c.getJSONObject("roadSense");
        assertFalse("roadSense.deviceId leaked", rs.has("deviceId"));
        assertFalse(rs.getBoolean("crowdUpload"));
        assertEquals("https://sync.example.com", rs.getString("syncWorkerUrl"));
    }

    @Test
    public void dropsTheLiveHotspotPassword() throws Exception {
        JSONObject c = new JSONObject();
        c.put("hotspotState", new JSONObject()
                .put("apState", "ON")
                .put("activePassword", "fake-live-hotspot-pass"));

        QualitySettingsApiHandler.redactSecrets(c);

        assertFalse(c.getJSONObject("hotspotState").has("activePassword"));
        assertEquals("ON", c.getJSONObject("hotspotState").getString("apState"));
    }

    @Test
    public void dropsEncryptedArrayElements() throws Exception {
        JSONObject c = new JSONObject();
        c.put("someFutureIntegration", new JSONObject()
                .put("keys", new JSONArray().put("ENC:JJJJ-fake").put("plain").put("ENC:KKKK-fake")));

        QualitySettingsApiHandler.redactSecrets(c);

        JSONArray keys = c.getJSONObject("someFutureIntegration").getJSONArray("keys");
        assertEquals(1, keys.length());
        assertEquals("plain", keys.getString(0));
    }

    @Test
    public void stripsEncryptedValuesInAnySectionAtAnyDepth() throws Exception {
        // A credential a later feature adds goes through CredentialCipher (ENC:), so the
        // sweep covers it without anyone remembering to extend the key list.
        JSONObject c = new JSONObject();
        JSONObject inner = new JSONObject();
        inner.put("secret", "ENC:GGGG-fake-encrypted-blob");
        inner.put("label", "kept");
        JSONObject entry = new JSONObject();
        entry.put("token", "ENC:HHHH-fake-encrypted-blob");
        entry.put("name", "kept");
        JSONObject future = new JSONObject();
        future.put("inner", inner);
        future.put("list", new JSONArray().put(entry));
        future.put("topLevelKey", "ENC:IIII-fake-encrypted-blob");
        c.put("someFutureIntegration", future);

        QualitySettingsApiHandler.redactSecrets(c);

        assertNoCiphertext("config", c);
        JSONObject f = c.getJSONObject("someFutureIntegration");
        assertFalse(f.has("topLevelKey"));
        assertEquals("kept", f.getJSONObject("inner").getString("label"));
        assertEquals("kept", f.getJSONArray("list").getJSONObject(0).getString("name"));
    }

    @Test
    public void stripsEverySecretExposedThroughTheEndpoint() throws Exception {
        JSONObject c = sampleConfig();
        QualitySettingsApiHandler.redactSecrets(c);

        assertFalse("device secret leaked", c.getJSONObject("auth").has("deviceSecret"));

        JSONObject byd = c.getJSONObject("bydCloud");
        assertFalse(byd.has("loginKey"));
        assertFalse(byd.has("signPassword"));
        assertFalse(byd.has("commandPwd"));
        assertFalse(byd.has("rawPassword"));

        assertFalse(c.getJSONObject("telegram").has("botToken"));
        assertFalse(c.getJSONObject("navMap").has("routingApiKey"));
        assertFalse(c.getJSONObject("genAi").has("apiKey"));
        assertFalse("genAi stt key leaked", c.getJSONObject("genAi").has("sttApiKey"));
        assertFalse("genAi tts key leaked", c.getJSONObject("genAi").has("ttsApiKey"));
        assertFalse("genAi search key leaked", c.getJSONObject("genAi").has("searchApiKey"));
        assertFalse("pinLock verifier leaked", c.has("pinLock"));
        assertFalse("safekeep credentials leaked", c.has("safeKeepCredentials"));

        assertNoCiphertext("config", c);
    }

    @Test
    public void keepsNonSecretFieldsTheUiReads() throws Exception {
        JSONObject c = sampleConfig();
        QualitySettingsApiHandler.redactSecrets(c);

        JSONObject byd = c.getJSONObject("bydCloud");
        assertTrue(byd.getBoolean("enabled"));
        assertEquals("owner@example.com", byd.getString("username"));
        assertEquals("LXXTESTVIN0000000", byd.getString("vin"));

        JSONObject navMap = c.getJSONObject("navMap");
        assertTrue(navMap.getBoolean("autoProjectCluster"));
        assertEquals("https://valhalla.example.com", navMap.getString("routingEndpoint"));

        assertTrue(c.getJSONObject("telegram").getBoolean("sendStartPing"));
        assertEquals("openai", c.getJSONObject("genAi").getString("provider"));
        assertTrue("auth.handedOff dropped", c.getJSONObject("auth").getBoolean("handedOff"));
        assertEquals("h264", c.getJSONObject("recording").getString("codec"));
    }

    @Test
    public void toleratesNullAndMissingSections() throws Exception {
        QualitySettingsApiHandler.redactSecrets(null); // must not throw
        JSONObject empty = new JSONObject();
        QualitySettingsApiHandler.redactSecrets(empty); // no sections present
        assertEquals(0, empty.length());
    }
}
