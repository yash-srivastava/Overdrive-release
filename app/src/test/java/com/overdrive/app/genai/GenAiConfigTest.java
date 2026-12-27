package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.junit.Test;

public class GenAiConfigTest {

    @Test
    public void theOldDefaultTokenLimitReadsAsTheNewOne() {
        // #2373: 1200 cut reasoning models short. The field steps by 64 from 64, so a saved 1200 is the old
        // default, not an owner's choice.
        assertEquals(4096, GenAiConfig.DEFAULT_MAX_OUTPUT_TOKENS);
        assertEquals(4096, GenAiConfig.outputTokens(1200));
        assertEquals(1216, GenAiConfig.outputTokens(1216));
        assertEquals(1152, GenAiConfig.outputTokens(1152));
        assertEquals(8192, GenAiConfig.outputTokens(8192));
        assertEquals(64, GenAiConfig.outputTokens(64));
    }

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

    @Test
    public void realtimeVoiceDefaultsToTheProviderDefault() {
        GenAiConfig openAi = new GenAiConfig(
                true,
                GenAiConfig.PROVIDER_OPENAI,
                "https://api.openai.com",
                "example-model",
                "",
                "secret-value",
                1200);
        assertEquals("", openAi.realtimeVoice);
        assertEquals("marin", openAi.realtimeVoiceOrDefault());

        GenAiConfig gemini = new GenAiConfig(
                true,
                GenAiConfig.PROVIDER_GEMINI,
                "https://generativelanguage.googleapis.com",
                "example-model",
                "",
                "secret-value",
                1200);
        assertEquals("", gemini.realtimeVoice);
        assertEquals("Kore", gemini.realtimeVoiceOrDefault());
    }

    @Test
    public void chosenRealtimeVoiceIsKeptTrimmedAndExposed() {
        GenAiConfig config = new GenAiConfig(
                true,
                GenAiConfig.PROVIDER_OPENAI,
                "https://api.openai.com",
                "example-model",
                "example-realtime",
                "secret-value",
                1200,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", null, "  cedar  ");

        assertEquals("cedar", config.realtimeVoice);
        assertEquals("cedar", config.realtimeVoiceOrDefault());
        assertEquals("cedar", config.toPublicJson().optString("realtimeVoice"));
    }

    @Test
    public void cleanVoiceRejectsForeignUnknownWrongCaseAndNullNames() {
        assertEquals("cedar", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI, "cedar"));
        assertEquals("Puck", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_GEMINI, "Puck"));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI, "Kore"));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_GEMINI, "marin"));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI, "unknown"));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI, "Marin"));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI, null));
        assertEquals("", GenAiConfig.cleanVoice(
                GenAiConfig.PROVIDER_OPENAI_COMPATIBLE, "marin"));
    }

    private static CloudVoiceSettings voice(String sttModel, String ttsModel,
            String ttsVoice) {
        return new CloudVoiceSettings(sttModel, "", "",
                ttsModel, ttsVoice, "", "", "", null);
    }

    private static GenAiConfig config(boolean enabled, String provider,
            String model, String realtimeModel, String apiKey,
            CloudVoiceSettings cloudVoice) {
        String baseUrl = GenAiConfig.defaultBaseUrl(provider);
        if (GenAiConfig.PROVIDER_OPENAI_COMPATIBLE.equals(provider)) {
            baseUrl = "http://192.168.1.20:11434";
        }
        return new GenAiConfig(enabled, provider, baseUrl, model,
                realtimeModel, apiKey, 4096,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", null, "", cloudVoice);
    }

    @Test
    public void cloudVoiceNeedsTheCompatibleProviderAndAllThreeValues() {
        CloudVoiceSettings full = voice("stt-model", "tts-model", "Nova");
        assertTrue(config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", full).isCloudVoiceConfigured());
        // Each missing value turns it off.
        assertFalse(config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", voice("", "tts-model", "Nova"))
                .isCloudVoiceConfigured());
        assertFalse(config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", voice("stt-model", "", "Nova"))
                .isCloudVoiceConfigured());
        assertFalse(config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", voice("stt-model", "tts-model", ""))
                .isCloudVoiceConfigured());
        // Disabled GenAI turns it off.
        assertFalse(config(false, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", full).isCloudVoiceConfigured());
    }

    @Test
    public void cloudVoiceIsOffForTheOtherProviders() {
        CloudVoiceSettings full = voice("stt-model", "tts-model", "Nova");
        assertFalse(config(true, GenAiConfig.PROVIDER_OPENAI,
                "example-model", "", "secret-value", full)
                .isCloudVoiceConfigured());
        assertFalse(config(true, GenAiConfig.PROVIDER_GEMINI,
                "example-model", "", "secret-value", full)
                .isCloudVoiceConfigured());
    }

    @Test
    public void realtimeConfiguredIsUnchangedByCloudVoice() {
        CloudVoiceSettings full = voice("stt-model", "tts-model", "Nova");
        assertTrue(config(true, GenAiConfig.PROVIDER_OPENAI,
                "example-model", "example-realtime", "secret-value", full)
                .isRealtimeConfigured());
        assertFalse(config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "example-model", "", "key", full).isRealtimeConfigured());
    }

    @Test
    public void publicJsonExposesCloudVoiceWithoutTheKeys() {
        CloudVoiceSettings withKeys = new CloudVoiceSettings(
                "stt-model", "", "stt-secret", "tts-model", "Nova", "", "tts-secret",
                "", null);
        JSONObject json = config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", withKeys).toPublicJson();
        assertEquals("stt-model", json.optString("sttModel"));
        assertEquals("tts-model", json.optString("ttsModel"));
        assertEquals("Nova", json.optString("ttsVoice"));
        assertFalse(json.has("sttApiKey"));
        assertFalse(json.has("ttsApiKey"));
        assertFalse(json.toString().contains("stt-secret"));
        assertFalse(json.toString().contains("tts-secret"));
        assertTrue(json.optBoolean("sttApiKeyConfigured"));
        assertTrue(json.optBoolean("ttsApiKeyConfigured"));
        assertTrue(json.optBoolean("cloudVoiceConfigured"));
    }

    private static CloudVoiceSettings withSearch(String provider, String apiKey) {
        return new CloudVoiceSettings("", "", "", "", "", "", "", "", null,
                new CloudSearchSettings(provider, apiKey));
    }

    private static CloudVoiceSettings withSearxng(String baseUrl) {
        return new CloudVoiceSettings("", "", "", "", "", "", "", "", null,
                new CloudSearchSettings(CloudSearchSettings.PROVIDER_SEARXNG, baseUrl, ""));
    }

    @Test
    public void searchTargetIsNullWhenOffOrWithoutAKey() {
        assertNull(config(true, GenAiConfig.PROVIDER_OPENAI, "example-model", "",
                "secret-value", withSearch("", "")).searchTarget());
        assertNull(config(true, GenAiConfig.PROVIDER_OPENAI, "example-model", "",
                "secret-value", withSearch("openai", "")).searchTarget());
        assertNull(config(true, GenAiConfig.PROVIDER_OPENAI, "example-model", "",
                "secret-value", withSearch("", "search-secret")).searchTarget());
    }

    @Test
    public void searchTargetIsNullForSearxng() {
        // The owner's own search server is not an AI provider; cloudWebSearch talks to it.
        assertNull(config(true, GenAiConfig.PROVIDER_OPENAI, "example-model", "",
                "secret-value", withSearxng("https://search.example.org")).searchTarget());
        assertNull(config(true, GenAiConfig.PROVIDER_OPENAI, "example-model", "",
                "secret-value", withSearxng("")).searchTarget());
    }

    @Test
    public void searchTargetUsesOnlyTheSearchVendorsOwnAddressAndKey() throws Exception {
        // The main config points somewhere else, with its own key and headers.
        JSONObject headers = new JSONObject().put("X-Route", "tenant-1");
        GenAiConfig main = new GenAiConfig(true,
                GenAiConfig.PROVIDER_OPENAI_COMPATIBLE, "http://192.168.1.20:11434",
                "main-model", "", "main-secret", 4096,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", headers, "",
                withSearch("openai", "search-secret"));

        GenAiConfig openAi = main.searchTarget();
        assertNotNull(openAi);
        assertEquals(GenAiConfig.PROVIDER_OPENAI, openAi.provider);
        assertEquals("https://api.openai.com", openAi.baseUrl);
        assertEquals("search-secret", openAi.apiKey);
        assertEquals(GenAiRuntime.WEB_SEARCH_FALLBACK_MODEL, openAi.model);
        assertEquals(0, openAi.customHeaders.length());
        assertTrue(openAi.enabled);

        GenAiConfig gemini = new GenAiConfig(true,
                GenAiConfig.PROVIDER_OPENAI, "https://api.openai.com",
                "main-model", "", "main-secret", 4096,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", headers, "",
                withSearch("gemini", "search-secret")).searchTarget();
        assertNotNull(gemini);
        assertEquals(GenAiConfig.PROVIDER_GEMINI, gemini.provider);
        assertEquals("https://generativelanguage.googleapis.com", gemini.baseUrl);
        assertEquals("search-secret", gemini.apiKey);
        assertEquals(GenAiRuntime.GEMINI_SEARCH_MODELS[0], gemini.model);
        assertEquals(0, gemini.customHeaders.length());
    }

    @Test
    public void publicJsonExposesTheSearchProviderWithoutTheKey() {
        GenAiConfig config = config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                "text-model", "", "key", withSearch("gemini", "search-secret"));
        JSONObject json = config.toPublicJson();
        assertEquals("gemini", json.optString("searchProvider"));
        assertTrue(json.optBoolean("searchApiKeyConfigured"));
        assertTrue(json.optBoolean("webSearchConfigured"));
        assertFalse(json.has("searchApiKey"));
        assertFalse(json.toString().contains("search-secret"));
    }

    @Test
    public void pageOffersTheSameRealtimeVoices() throws Exception {
        String script = readProjectFile("src/main/assets/web/shared/genai.js");
        int start = script.indexOf("var REALTIME_VOICES");
        assertTrue(start >= 0);
        int end = script.indexOf("};", start);
        assertTrue(end > start);
        String block = script.substring(start, end);

        assertEquals(GenAiConfig.OPENAI_VOICES,
                quotedNames(block, "openai:"));
        assertEquals(GenAiConfig.GEMINI_VOICES,
                quotedNames(block, "gemini:"));
    }

    private static List<String> quotedNames(String block, String marker) {
        int listStart = block.indexOf(marker);
        assertTrue(listStart >= 0);
        int open = block.indexOf('[', listStart);
        int close = block.indexOf(']', open);
        assertTrue(open >= 0 && close > open);
        String list = block.substring(open, close);
        List<String> names = new ArrayList<>();
        int from = 0;
        while (true) {
            int openQuote = list.indexOf('\'', from);
            if (openQuote < 0) break;
            int closeQuote = list.indexOf('\'', openQuote + 1);
            assertTrue(closeQuote > openQuote);
            names.add(list.substring(openQuote + 1, closeQuote));
            from = closeQuote + 1;
        }
        return names;
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
