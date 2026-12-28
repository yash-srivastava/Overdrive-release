package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.function.UnaryOperator;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The web search of cloud voice: the provider (off by default), its key, the
 * merge rules on the stored text, and the public shape. The real cipher needs
 * the device id and android Base64, so the tests stand in for it with
 * reversible fakes, the same way the BYD-cloud tests do.
 */
public class CloudSearchSettingsTest {

    private static final UnaryOperator<String> FAKE_DECRYPT =
            s -> s.startsWith("ENC:") ? s.substring(4) : s;
    private static final UnaryOperator<String> FAKE_ENCRYPT =
            s -> s.isEmpty() ? s : "ENC:" + s;

    private static String enc(String plain) {
        return plain.isEmpty() ? "" : "ENC:" + plain;
    }

    private static JSONObject stored(String provider, String key) throws Exception {
        return new JSONObject()
                .put("searchProvider", provider)
                .put("searchApiKey", key);
    }

    private static JSONObject fullStored() throws Exception {
        return stored("openai", enc("search-secret"));
    }

    /** Asserts that {@code run} fails with {@link GenAiConfig.InvalidSetting} and this message. */
    private static void assertInvalid(String english, Runnable run) {
        try {
            run.run();
            fail("Expected an invalid setting: " + english);
        } catch (GenAiConfig.InvalidSetting e) {
            assertEquals(english, e.getMessage());
        }
    }

    @Test
    public void offIsTheDefault() {
        assertEquals("", CloudSearchSettings.EMPTY.provider);
        assertEquals("", CloudSearchSettings.EMPTY.apiKey);
        assertFalse(CloudSearchSettings.EMPTY.isConfigured());
    }

    @Test
    public void theProviderIsTrimmedAndLowerCased() {
        assertEquals("openai", CloudSearchSettings.cleanProvider("  OpenAI "));
        assertEquals("gemini", CloudSearchSettings.cleanProvider("GEMINI"));
        assertEquals("", CloudSearchSettings.cleanProvider(null));
        assertEquals("", CloudSearchSettings.cleanProvider(""));
        assertEquals("", CloudSearchSettings.cleanProvider("  "));
        assertEquals("", CloudSearchSettings.cleanProvider("off"));
        assertEquals("", CloudSearchSettings.cleanProvider("OFF"));
    }

    @Test
    public void anUnsupportedProviderFailsTheSave() {
        assertInvalid("Unsupported web search provider.",
                () -> CloudSearchSettings.cleanProvider("anthropic"));
        assertInvalid("Unsupported web search provider.",
                () -> CloudSearchSettings.cleanProvider("openai_compatible"));
        assertInvalid("Unsupported web search provider.",
                () -> CloudSearchSettings.cleanProvider("duckduckgo"));
    }

    @Test
    public void aProviderAndAKeyConfigureSearch() throws Exception {
        assertTrue(new CloudSearchSettings("openai", "secret").isConfigured());
        assertFalse(new CloudSearchSettings("openai", "").isConfigured());
        assertFalse(new CloudSearchSettings("", "secret").isConfigured());
        assertFalse(new CloudSearchSettings("openai", null).isConfigured());
    }

    @Test
    public void loadsTheStoredValues() throws Exception {
        CloudSearchSettings loaded = CloudSearchSettings.fromSection(fullStored(),
                FAKE_DECRYPT);
        assertEquals("openai", loaded.provider);
        assertEquals("search-secret", loaded.apiKey);
    }

    @Test
    public void anInvalidStoredProviderLoadsAsOff() throws Exception {
        CloudSearchSettings loaded = CloudSearchSettings.fromSection(
                stored("anthropic", enc("search-secret")), FAKE_DECRYPT);
        assertEquals("", loaded.provider);
        // The key still loads, so a later save that names a provider can use it.
        assertEquals("search-secret", loaded.apiKey);
    }

    @Test
    public void anAbsentProviderKeepsTheStoredOne() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("model", "something"), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("openai", result.settings.provider);
        assertEquals("search-secret", result.settings.apiKey);
        assertEquals(enc("search-secret"), result.storedKey);
    }

    @Test
    public void anUntouchedKeyIsStoredByteForByte() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject(), fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals(enc("search-secret"), result.storedKey);
    }

    @Test
    public void theClearFlagErasesTheKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("clearSearchApiKey", true), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.storedKey);
        assertEquals("openai", result.settings.provider);
        assertEquals("", result.settings.apiKey);
    }

    @Test
    public void aBlankProviderErasesTheKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchProvider", ""), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.settings.provider);
        assertEquals("", result.storedKey);
        assertFalse(result.settings.isConfigured());
    }

    @Test
    public void aChangedProviderErasesWithoutANewKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchProvider", "gemini"), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("gemini", result.settings.provider);
        assertEquals("", result.storedKey);
    }

    @Test
    public void aTypedKeyIsEncrypted() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchApiKey", "fresh-search"), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals(enc("fresh-search"), result.storedKey);
        assertEquals("fresh-search", result.settings.apiKey);
    }

    @Test
    public void aChangedProviderWithANewKeyKeepsThatKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchProvider", "gemini")
                        .put("searchApiKey", "fresh-search"),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("gemini", result.settings.provider);
        assertEquals(enc("fresh-search"), result.storedKey);
    }

    @Test
    public void aTypedKeyWithoutAProviderFailsTheSave() throws Exception {
        final JSONObject posted =
                new JSONObject().put("searchApiKey", "fresh-search");
        final JSONObject existing = stored("", "");
        assertInvalid("Choose a web search provider for its API key.",
                () -> CloudSearchSettings.merge(
                        posted, existing, FAKE_ENCRYPT, FAKE_DECRYPT));
    }

    @Test
    public void aKeyLongerThanTheLimitFailsTheSave() throws Exception {
        final StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < GenAiConfig.MAX_API_KEY_CHARS + 1; i++) {
            tooLong.append('a');
        }
        final JSONObject posted =
                new JSONObject().put("searchApiKey", tooLong.toString());
        final JSONObject existing = fullStored();
        assertInvalid("API key is too long.",
                () -> CloudSearchSettings.merge(
                        posted, existing, FAKE_ENCRYPT, FAKE_DECRYPT));
    }

    @Test
    public void aFailedEncryptionAbortsTheSave() throws Exception {
        UnaryOperator<String> failingEncrypt = s -> s;
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchApiKey", "fresh-search"), fullStored(),
                failingEncrypt, FAKE_DECRYPT);
        assertNull(result.storedKey);
    }

    @Test
    public void anUndecryptableStoredKeySurvivesAnUnrelatedSave() throws Exception {
        JSONObject existing = fullStored().put("searchApiKey", "ENC:garbage");
        UnaryOperator<String> undecryptable =
                s -> s.equals("ENC:garbage") ? "" : FAKE_DECRYPT.apply(s);
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("model", "something"), existing,
                FAKE_ENCRYPT, undecryptable);
        assertEquals("ENC:garbage", result.storedKey);
    }

    @Test
    public void putIntoWritesAllThreeValues() throws Exception {
        CloudSearchSettings settings = new CloudSearchSettings("gemini", "secret");
        JSONObject section = new JSONObject();
        settings.putInto(section, enc("secret"));
        assertEquals("gemini", section.optString("searchProvider"));
        assertEquals("", section.optString("searchBaseUrl"));
        assertEquals("ENC:secret", section.optString("searchApiKey"));
        assertEquals(3, section.length());
    }

    @Test
    public void publicJsonHasTheValuesButNoKey() throws Exception {
        CloudSearchSettings loaded = CloudSearchSettings.fromSection(fullStored(),
                FAKE_DECRYPT);
        JSONObject json = new JSONObject();
        loaded.writePublicJson(json);
        assertEquals("openai", json.optString("searchProvider"));
        assertTrue(json.optBoolean("searchApiKeyConfigured"));
        assertTrue(json.optBoolean("webSearchConfigured"));
        assertFalse(json.has("searchApiKey"));
        assertFalse(json.toString().contains("search-secret"));
    }

    @Test
    public void publicJsonShowsWebSearchOffWithoutAProvider() throws Exception {
        JSONObject json = new JSONObject();
        new CloudSearchSettings("", "orphan-key").writePublicJson(json);
        assertEquals("", json.optString("searchProvider"));
        // The key is reported by presence; web search still needs a provider.
        assertTrue(json.optBoolean("searchApiKeyConfigured"));
        assertFalse(json.optBoolean("webSearchConfigured"));
        assertFalse(json.has("searchApiKey"));
    }

    @Test
    public void theVoiceMergeKeepsSearchWhenTheInputDoesNotMentionIt() throws Exception {
        JSONObject existing = fullStored().put("sttModel", "stt-model");
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("ttsModel", "tts-model"), existing,
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("openai", result.settings.search.provider);
        assertEquals("search-secret", result.settings.search.apiKey);
        assertEquals(enc("search-secret"), result.searchStoredKey);
    }

    // ── SearXNG ─────────────────────────────────────────────────────────────────

    @Test
    public void searxngIsAProviderWithAnAddressAndNoKey() {
        assertEquals("searxng", CloudSearchSettings.cleanProvider(" SearXNG "));
        assertEquals("searxng", CloudSearchSettings.cleanProvider("SEARXNG"));
        CloudSearchSettings ready =
                new CloudSearchSettings("searxng", "https://search.example.org", "");
        assertEquals("searxng", ready.provider);
        assertEquals("https://search.example.org", ready.baseUrl);
        assertEquals("", ready.apiKey);
        assertTrue(ready.isConfigured());
        // A key alone is not enough for SearXNG.
        assertFalse(new CloudSearchSettings("searxng", "", "secret").isConfigured());
    }

    @Test
    public void theAddressIsNormalisedLikeACompatibleUrl() {
        CloudSearchSettings https = new CloudSearchSettings(
                "searxng", "  https://search.example.org/  ", "");
        assertEquals("https://search.example.org", https.baseUrl);
        JSONObject section = new JSONObject();
        https.writePublicJson(section);
        assertEquals("https://search.example.org", section.optString("searchBaseUrl"));
    }

    @Test
    public void aPublicAddressOverPlainHttpFailsTheSave() {
        assertInvalid("HTTP compatible endpoints must use localhost or a private IP address.",
                () -> new CloudSearchSettings("searxng", "http://search.example.org", ""));
        assertInvalid("Provider URL must use HTTP or HTTPS.",
                () -> new CloudSearchSettings("searxng", "ftp://search.example.org", ""));
        CloudSearchSettings local = new CloudSearchSettings(
                "searxng", "http://192.168.1.30:8888", "");
        assertEquals("http://192.168.1.30:8888", local.baseUrl);
    }

    @Test
    public void aSearxngProviderWithABlankAddressIsSimplyNotConfigured() {
        CloudSearchSettings blank = new CloudSearchSettings("searxng", "", "");
        assertEquals("searxng", blank.provider);
        assertEquals("", blank.baseUrl);
        assertFalse(blank.isConfigured());
    }

    @Test
    public void anInvalidStoredAddressLoadsAsBlank() throws Exception {
        CloudSearchSettings loaded = CloudSearchSettings.fromSection(
                new JSONObject().put("searchProvider", "searxng")
                        .put("searchBaseUrl", "not a url"),
                FAKE_DECRYPT);
        assertEquals("searxng", loaded.provider);
        assertEquals("", loaded.baseUrl);
        assertFalse(loaded.isConfigured());
    }

    @Test
    public void anAbsentAddressKeepsTheStoredOne() throws Exception {
        JSONObject existing = new JSONObject().put("searchProvider", "searxng")
                .put("searchBaseUrl", "https://search.example.org");
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("sttModel", "stt-model"), existing,
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("https://search.example.org", result.settings.baseUrl);
    }

    @Test
    public void aPostedAddressIsValidated() throws Exception {
        final JSONObject posted = new JSONObject().put("searchProvider", "searxng")
                .put("searchBaseUrl", "http://search.example.org");
        final JSONObject existing = stored("searxng", "");
        assertInvalid("HTTP compatible endpoints must use localhost or a private IP address.",
                () -> CloudSearchSettings.merge(
                        posted, existing, FAKE_ENCRYPT, FAKE_DECRYPT));
    }

    @Test
    public void searxngAlwaysDropsTheStoredKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchProvider", "searxng")
                        .put("searchBaseUrl", "https://search.example.org"),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("searxng", result.settings.provider);
        assertEquals("", result.storedKey);
        assertEquals("", result.settings.apiKey);
    }

    @Test
    public void searxngIgnoresATypedKey() throws Exception {
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchProvider", "searxng")
                        .put("searchBaseUrl", "https://search.example.org")
                        .put("searchApiKey", "typed-key"),
                stored("", ""), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.storedKey);
        assertEquals("", result.settings.apiKey);
        assertTrue(result.settings.isConfigured());
    }

    @Test
    public void aTypedKeyWhileSearxngIsStoredIsIgnored() throws Exception {
        // A key typed while SearXNG is chosen would be sent nowhere, so it is not an error
        // and it is not stored.
        CloudSearchSettings.MergeResult result = CloudSearchSettings.merge(
                new JSONObject().put("searchApiKey", "typed-key"),
                stored("searxng", "").put("searchBaseUrl", "https://search.example.org"),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.storedKey);
    }

    @Test
    public void publicJsonShowsTheAddressButNoKey() throws Exception {
        CloudSearchSettings loaded = CloudSearchSettings.fromSection(
                new JSONObject().put("searchProvider", "searxng")
                        .put("searchBaseUrl", "https://search.example.org"),
                FAKE_DECRYPT);
        JSONObject json = new JSONObject();
        loaded.writePublicJson(json);
        assertEquals("searxng", json.optString("searchProvider"));
        assertEquals("https://search.example.org", json.optString("searchBaseUrl"));
        assertFalse(json.optBoolean("searchApiKeyConfigured"));
        assertTrue(json.optBoolean("webSearchConfigured"));
        assertFalse(json.has("searchApiKey"));
    }
}
