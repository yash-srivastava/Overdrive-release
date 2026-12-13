package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class GenAiConfigTest {

    @Test
    public void publicConfigNeverContainsCredential() {
        GenAiConfig config = new GenAiConfig(
                true,
                GenAiConfig.PROVIDER_OPENAI,
                "https://api.openai.com/",
                "example-model",
                "example-realtime",
                "secret-value",
                1200);

        JSONObject publicJson = config.toPublicJson();
        assertFalse(publicJson.has("apiKey"));
        assertFalse(publicJson.toString().contains("secret-value"));
        assertTrue(publicJson.optBoolean("apiKeyConfigured"));
        assertEquals("https://api.openai.com",
                publicJson.optString("baseUrl"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void providerUrlRejectsEmbeddedCredentials() {
        GenAiConfig.normalizeBaseUrlOrDefault(
                "https://user:secret@example.com", GenAiConfig.PROVIDER_OPENAI);
    }

    @Test(expected = IllegalArgumentException.class)
    public void firstPartyProviderRejectsCleartextHttp() {
        GenAiConfig.normalizeBaseUrlOrDefault(
                "http://api.openai.com", GenAiConfig.PROVIDER_OPENAI);
    }

    @Test(expected = IllegalArgumentException.class)
    public void compatibleProviderRejectsPublicCleartextHttp() {
        GenAiConfig.normalizeBaseUrlOrDefault(
                "http://example.com", GenAiConfig.PROVIDER_OPENAI_COMPATIBLE);
    }

    @Test
    public void compatibleProviderAllowsPrivateCleartextHttp() {
        assertEquals("http://192.168.1.20:11434",
                GenAiConfig.normalizeBaseUrlOrDefault(
                        "http://192.168.1.20:11434/",
                        GenAiConfig.PROVIDER_OPENAI_COMPATIBLE));
    }

    @Test
    public void providerSwitchRequiresANewCredential() throws Exception {
        assertFalse(GenAiConfig.hasNewApiKey(new JSONObject()));
        assertFalse(GenAiConfig.hasNewApiKey(
                new JSONObject().put("apiKey", "   ")));
        assertTrue(GenAiConfig.hasNewApiKey(
                new JSONObject().put("apiKey", "new-provider-key")));
    }

    @Test
    public void credentialScopeIsBoundToSchemeHostAndPort() {
        assertTrue(GenAiConfig.sameCredentialOrigin(
                "https://api.openai.com",
                "https://api.openai.com/v1"));
        assertTrue(GenAiConfig.sameCredentialOrigin(
                "https://api.openai.com",
                "https://api.openai.com:443"));
        assertFalse(GenAiConfig.sameCredentialOrigin(
                "https://api.openai.com",
                "https://proxy.example"));
        assertFalse(GenAiConfig.sameCredentialOrigin(
                "http://192.168.1.20:11434",
                "http://192.168.1.20:8080"));
    }

    @Test
    public void customHeadersKeepValuesAndDropBlankEntries() throws Exception {
        JSONObject headers = GenAiConfig.normalizeCustomHeaders(new JSONObject()
                .put("x-opencode-session", " ses_0a1b2c3d4e5fABCDEFGHIJKLMN ")
                .put("X-Client-Name", "overdrive")
                .put("x-blank", "   "));
        assertEquals("ses_0a1b2c3d4e5fABCDEFGHIJKLMN",
                headers.optString("x-opencode-session"));
        assertEquals("overdrive", headers.optString("X-Client-Name"));
        assertFalse(headers.has("x-blank"));
        assertEquals(2, headers.length());
    }

    @Test(expected = IllegalArgumentException.class)
    public void customHeadersRejectTransportHeaders() throws Exception {
        GenAiConfig.normalizeCustomHeaders(
                new JSONObject().put("Authorization", "Bearer other"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void customHeadersRejectNewlinesInValues() throws Exception {
        GenAiConfig.normalizeCustomHeaders(
                new JSONObject().put("x-test", "one\r\ntwo"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void customHeadersRejectNonAsciiValues() throws Exception {
        GenAiConfig.normalizeCustomHeaders(
                new JSONObject().put("x-test", "caf\u00e9"));
    }

    @Test
    public void customHeadersAcceptTabAndPrintableAscii() throws Exception {
        JSONObject headers = GenAiConfig.normalizeCustomHeaders(new JSONObject()
                .put("x-test", "Bearer a-b_c.d~e\tf"));
        assertEquals("Bearer a-b_c.d~e\tf", headers.optString("x-test"));
    }

    @Test
    public void blankHeaderValueKeepsTheSavedOne() throws Exception {
        JSONObject saved = new JSONObject()
                .put("x-opencode-session", "ses_saved")
                .put("x-dropped", "gone");
        JSONObject merged = GenAiConfig.mergeCustomHeaders(
                new JSONObject()
                        .put("x-opencode-session", "  ")
                        .put("x-new", "fresh"),
                saved);
        assertEquals("ses_saved", merged.optString("x-opencode-session"));
        assertEquals("fresh", merged.optString("x-new"));
        assertFalse(merged.has("x-dropped"));
    }

    @Test
    public void savedHeaderValuesFollowTheCredentialTarget() throws Exception {
        JSONObject saved = new JSONObject().put("x-gateway-token", "saved");
        assertEquals("saved", GenAiConfig.savedHeadersForTarget(saved,
                "openai_compatible", "https://gw.example",
                "openai_compatible", "https://gw.example/v1")
                .optString("x-gateway-token"));
        assertTrue(GenAiConfig.savedHeadersForTarget(saved,
                "openai_compatible", "https://gw.example",
                "openai_compatible", "https://other.example")
                .length() == 0);
        assertTrue(GenAiConfig.savedHeadersForTarget(saved,
                "openai_compatible", "https://gw.example",
                "openai", "https://gw.example")
                .length() == 0);
    }

    @Test(expected = IllegalArgumentException.class)
    public void customHeadersRejectInvalidNames() throws Exception {
        GenAiConfig.normalizeCustomHeaders(
                new JSONObject().put("x test", "value"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void customHeadersRejectTooManyEntries() throws Exception {
        JSONObject headers = new JSONObject();
        for (int i = 0; i < GenAiConfig.MAX_CUSTOM_HEADERS + 1; i++) {
            headers.put("x-test-" + i, "value");
        }
        GenAiConfig.normalizeCustomHeaders(headers);
    }

    @Test
    public void configCarriesCustomHeadersToThePublicShape() throws Exception {
        JSONObject headers = new JSONObject()
                .put("x-opencode-session", "ses_0a1b2c3d4e5fABCDEFGHIJKLMN");
        GenAiConfig config = new GenAiConfig(
                true,
                GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "https://opencode.ai/inference/go/openai/v1",
                "glm-5.3-flash",
                "",
                "secret-value",
                1200,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", headers);

        JSONObject publicJson = config.toPublicJson();
        JSONObject publicHeaders = publicJson.optJSONObject("customHeaders");
        assertTrue(publicHeaders.has("x-opencode-session"));
        assertEquals("", publicHeaders.optString("x-opencode-session"));
        assertFalse(publicJson.toString().contains("ses_0a1b2c3d4e5fABCDEFGHIJKLMN"));
        assertFalse(publicJson.toString().contains("secret-value"));
    }
}
