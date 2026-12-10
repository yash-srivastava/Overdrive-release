package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Iterator;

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

        return c;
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
        assertFalse("pinLock verifier leaked", c.has("pinLock"));
        assertFalse("safekeep credentials leaked", c.has("safeKeepCredentials"));

        // No ENC: ciphertext survives anywhere in the one-level sections.
        for (Iterator<String> sections = c.keys(); sections.hasNext(); ) {
            String section = sections.next();
            JSONObject o = c.optJSONObject(section);
            if (o == null) continue;
            for (Iterator<String> fields = o.keys(); fields.hasNext(); ) {
                String k = fields.next();
                String v = o.optString(k, "");
                assertFalse(section + "." + k + " still holds ciphertext", v.startsWith("ENC:"));
            }
        }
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
