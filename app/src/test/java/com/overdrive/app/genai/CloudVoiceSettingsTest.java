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
 * Cloud speech settings: load, merge (keep / erase on the stored text), and the
 * public shape. The real cipher needs the device id and android Base64, so the
 * tests stand in for it with reversible fakes, the same way the BYD-cloud tests
 * do.
 */
public class CloudVoiceSettingsTest {

    private static final UnaryOperator<String> FAKE_DECRYPT =
            s -> s.startsWith("ENC:") ? s.substring(4) : s;
    private static final UnaryOperator<String> FAKE_ENCRYPT =
            s -> s.isEmpty() ? s : "ENC:" + s;

    private static String enc(String plain) {
        return plain.isEmpty() ? "" : "ENC:" + plain;
    }

    private static JSONObject stored(String sttModel, String sttUrl, String sttKey,
            String ttsModel, String ttsVoice, String ttsUrl, String ttsKey)
            throws Exception {
        return new JSONObject()
                .put("sttModel", sttModel)
                .put("sttBaseUrl", sttUrl)
                .put("sttApiKey", sttKey)
                .put("ttsModel", ttsModel)
                .put("ttsVoice", ttsVoice)
                .put("ttsBaseUrl", ttsUrl)
                .put("ttsApiKey", ttsKey);
    }

    private static JSONObject fullStored() throws Exception {
        return stored("stt-model", "http://192.168.1.20:11434", enc("stt-secret"),
                "tts-model", "Nova", "http://192.168.1.20:11434", enc("tts-secret"));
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
    public void loadsTheStoredValues() throws Exception {
        CloudVoiceSettings loaded = CloudVoiceSettings.fromSection(fullStored(),
                FAKE_DECRYPT);
        assertEquals("stt-model", loaded.sttModel);
        assertEquals("http://192.168.1.20:11434", loaded.sttBaseUrl);
        assertEquals("stt-secret", loaded.sttApiKey);
        assertEquals("tts-model", loaded.ttsModel);
        assertEquals("Nova", loaded.ttsVoice);
        assertEquals("http://192.168.1.20:11434", loaded.ttsBaseUrl);
        assertEquals("tts-secret", loaded.ttsApiKey);
    }

    @Test
    public void anInvalidStoredValueLoadsAsBlank() throws Exception {
        // A corrupt URL, model or voice loads blank; the keys still load.
        CloudVoiceSettings loaded = CloudVoiceSettings.fromSection(
                stored("stt-model", "not a url at all", enc("stt-secret"),
                        "tts-model", "bad\nvoice", "ftp://wrong-scheme.example",
                        enc("tts-secret")),
                FAKE_DECRYPT);
        assertEquals("", loaded.sttBaseUrl);
        assertEquals("", loaded.ttsBaseUrl);
        assertEquals("", loaded.ttsVoice);
        assertEquals("stt-secret", loaded.sttApiKey);
        assertEquals("tts-secret", loaded.ttsApiKey);
    }

    @Test
    public void absentKeepsAndBlankClearsTheFields() throws Exception {
        CloudVoiceSettings merged = CloudVoiceSettings.merge(
                new JSONObject().put("ttsModel", "  "), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT).settings;
        // sttModel absent keeps the stored value; ttsModel blank clears it.
        assertEquals("stt-model", merged.sttModel);
        assertEquals("", merged.ttsModel);
        // The untouched voice and URLs keep their stored values.
        assertEquals("Nova", merged.ttsVoice);
        assertEquals("http://192.168.1.20:11434", merged.sttBaseUrl);
    }

    @Test
    public void anUntouchedKeyIsStoredByteForByte() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject(), fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals(enc("stt-secret"), result.sttStoredKey);
        assertEquals(enc("tts-secret"), result.ttsStoredKey);
        assertEquals("stt-secret", result.settings.sttApiKey);
        assertEquals("tts-secret", result.settings.ttsApiKey);
    }

    @Test
    public void anUndecryptableStoredKeySurvivesAnUnrelatedSave() throws Exception {
        // decrypt returns "" for the stored blob: at this moment it cannot be
        // recovered. A save that does not mention the key must still write the
        // stored ENC: text back untouched, not "" over it.
        JSONObject existing = fullStored().put("sttApiKey", "ENC:garbage");
        UnaryOperator<String> undecryptable =
                s -> s.equals("ENC:garbage") ? "" : FAKE_DECRYPT.apply(s);
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("insightSchedule", "daily"), existing,
                FAKE_ENCRYPT, undecryptable);
        assertEquals("ENC:garbage", result.sttStoredKey);
        assertEquals(enc("tts-secret"), result.ttsStoredKey);
    }

    @Test
    public void aTypedKeyIsEncrypted() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("sttApiKey", "fresh-stt"), fullStored(),
                FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals(enc("fresh-stt"), result.sttStoredKey);
        assertEquals("fresh-stt", result.settings.sttApiKey);
        // The other key was not touched.
        assertEquals(enc("tts-secret"), result.ttsStoredKey);
    }

    @Test
    public void aFailedEncryptionAbortsTheSave() throws Exception {
        // A cipher that fails open to plaintext must not be persisted: the
        // stored key comes back null so the caller aborts the whole save.
        UnaryOperator<String> failingEncrypt = s -> s;
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("sttApiKey", "fresh-stt"), fullStored(),
                failingEncrypt, FAKE_DECRYPT);
        assertNull(result.sttStoredKey);
    }

    @Test
    public void aBlankBaseUrlErasesItsKey() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("sttBaseUrl", "").put("ttsBaseUrl", ""),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.sttStoredKey);
        assertEquals("", result.ttsStoredKey);
        assertEquals("", result.settings.sttBaseUrl);
        assertEquals("", result.settings.ttsBaseUrl);
    }

    @Test
    public void aChangedOriginErasesWithoutANewKey() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("sttBaseUrl", "http://192.168.1.21:11434"),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.sttStoredKey);
        // The TTS base URL did not move, so its key is kept.
        assertEquals(enc("tts-secret"), result.ttsStoredKey);
    }

    @Test
    public void aChangedPathOnTheSameOriginKeepsTheKey() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("sttBaseUrl", "http://192.168.1.20:11434/v1"),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals(enc("stt-secret"), result.sttStoredKey);
    }

    @Test
    public void theClearFlagsEraseTheKeys() throws Exception {
        CloudVoiceSettings.MergeResult result = CloudVoiceSettings.merge(
                new JSONObject().put("clearSttApiKey", true)
                        .put("clearTtsApiKey", true),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
        assertEquals("", result.sttStoredKey);
        assertEquals("", result.ttsStoredKey);
    }

    @Test(expected = IllegalArgumentException.class)
    public void aTypedKeyWithoutItsOwnUrlFailsTheSave() throws Exception {
        // A newly typed key with a blank base URL would be sent nowhere.
        CloudVoiceSettings.merge(
                new JSONObject().put("sttApiKey", "fresh-stt")
                        .put("sttBaseUrl", ""),
                fullStored(), FAKE_ENCRYPT, FAKE_DECRYPT);
    }

    @Test
    public void theVoiceLimitsAreEnforced() {
        // Case kept, trimmed, any non-control characters, at most 80.
        assertEquals("Nova", CloudVoiceSettings.cleanCloudVoice("  Nova  "));
        assertEquals("a b-c.d_é", CloudVoiceSettings.cleanCloudVoice("a b-c.d_é"));
        StringBuilder eighty = new StringBuilder();
        for (int i = 0; i < 80; i++) eighty.append('a');
        assertEquals(80, CloudVoiceSettings.cleanCloudVoice(eighty.toString()).length());
    }

    @Test(expected = IllegalArgumentException.class)
    public void theVoiceRejectsControlCharacters() {
        CloudVoiceSettings.cleanCloudVoice("bad\nvoice");
    }

    @Test(expected = IllegalArgumentException.class)
    public void theVoiceRejectsMoreThanEightyCharacters() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 81; i++) sb.append('a');
        CloudVoiceSettings.cleanCloudVoice(sb.toString());
    }

    @Test
    public void publicJsonHasTheValuesButNoKey() throws Exception {
        CloudVoiceSettings loaded = CloudVoiceSettings.fromSection(fullStored(),
                FAKE_DECRYPT);
        JSONObject json = new JSONObject();
        loaded.writePublicJson(json);
        assertEquals("stt-model", json.optString("sttModel"));
        assertEquals("tts-model", json.optString("ttsModel"));
        assertEquals("Nova", json.optString("ttsVoice"));
        assertTrue(json.optBoolean("sttApiKeyConfigured"));
        assertTrue(json.optBoolean("ttsApiKeyConfigured"));
        assertFalse(json.has("sttApiKey"));
        assertFalse(json.has("ttsApiKey"));
        assertFalse(json.toString().contains("stt-secret"));
        assertFalse(json.toString().contains("tts-secret"));
    }

    @Test
    public void putIntoWritesAllNineValues() throws Exception {
        CloudVoiceSettings settings = new CloudVoiceSettings(
                "stt-model", "http://192.168.1.20:11434", "stt-secret",
                "tts-model", "Nova", "http://192.168.1.20:11434", "tts-secret",
                "", null);
        JSONObject section = new JSONObject();
        settings.putInto(section, enc("stt-secret"), enc("tts-secret"));
        assertEquals("stt-model", section.optString("sttModel"));
        assertEquals("http://192.168.1.20:11434", section.optString("sttBaseUrl"));
        assertEquals("ENC:stt-secret", section.optString("sttApiKey"));
        assertEquals("tts-model", section.optString("ttsModel"));
        assertEquals("Nova", section.optString("ttsVoice"));
        assertEquals("http://192.168.1.20:11434", section.optString("ttsBaseUrl"));
        assertEquals("ENC:tts-secret", section.optString("ttsApiKey"));
        assertEquals("", section.optString("ttsInstructions"));
        assertEquals("", section.optString("chatTemperature"));
        assertEquals(9, section.length());
    }

    // ── the speaking style ──────────────────────────────────────────────────────

    @Test
    public void speakingStyleTrimsAndKeepsLineBreaks() {
        assertEquals("calm", CloudVoiceSettings.cleanSpeakingStyle("  calm  "));
        assertEquals("a\nb", CloudVoiceSettings.cleanSpeakingStyle("a\nb"));
        assertEquals("a\nb", CloudVoiceSettings.cleanSpeakingStyle("a\r\nb"));
        assertEquals("a\nb", CloudVoiceSettings.cleanSpeakingStyle("a\rb"));
        assertEquals("", CloudVoiceSettings.cleanSpeakingStyle(null));
    }

    @Test
    public void speakingStyleAcceptsFiveHundredCharacters() {
        StringBuilder fiveHundred = new StringBuilder();
        for (int i = 0; i < 500; i++) fiveHundred.append('a');
        assertEquals(500,
                CloudVoiceSettings.cleanSpeakingStyle(fiveHundred.toString()).length());
    }

    @Test
    public void speakingStyleRejectsMoreThanFiveHundredCharacters() {
        final StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 501; i++) tooLong.append('a');
        assertInvalid("Speaking style is too long.",
                () -> CloudVoiceSettings.cleanSpeakingStyle(tooLong.toString()));
    }

    @Test
    public void speakingStyleRejectsControlCharactersButNotLineBreaks() {
        assertInvalid("Speaking style contains invalid characters.",
                () -> CloudVoiceSettings.cleanSpeakingStyle("calm\tand slow"));
        assertInvalid("Speaking style contains invalid characters.",
                () -> CloudVoiceSettings.cleanSpeakingStyle("calm\u0007and slow"));
    }

    // ── the chat temperature ────────────────────────────────────────────────────

    @Test
    public void anAbsentTemperatureIsNotSet() throws Exception {
        assertNull(CloudVoiceSettings.parseTemperature(null));
        assertNull(CloudVoiceSettings.parseTemperature(""));
        assertNull(CloudVoiceSettings.parseTemperature("  "));
        assertNull(CloudVoiceSettings.parseTemperature(JSONObject.NULL));
    }

    @Test
    public void aTemperatureInRangeIsKept() throws Exception {
        assertEquals(Double.valueOf(0.0), CloudVoiceSettings.parseTemperature(0));
        assertEquals(Double.valueOf(2.0), CloudVoiceSettings.parseTemperature(2));
        assertEquals(Double.valueOf(1.0), CloudVoiceSettings.parseTemperature(Integer.valueOf(1)));
        assertEquals(Double.valueOf(0.3), CloudVoiceSettings.parseTemperature("0.3"));
        assertEquals(Double.valueOf(1.0), CloudVoiceSettings.parseTemperature(" 1 "));
    }

    @Test
    public void aTemperatureOutOfRangeOrNotANumberIsRefusedAndNeverClamped() {
        String expected = "Temperature must be a number from 0 to 2.";
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature(-0.1));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature(2.01));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature("abc"));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature("NaN"));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature("Infinity"));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature(Boolean.TRUE));
        assertInvalid(expected, () -> CloudVoiceSettings.parseTemperature(new JSONObject()));
    }

    // ── load, merge and round trip of the two new values ────────────────────────

    @Test
    public void anAbsentNewValueKeepsTheStoredOneAndBlankClearsIt() throws Exception {
        JSONObject stored = fullStored()
                .put("ttsInstructions", "calm")
                .put("chatTemperature", 0.4);
        CloudVoiceSettings kept = CloudVoiceSettings.merge(
                new JSONObject(), stored, FAKE_ENCRYPT, FAKE_DECRYPT).settings;
        assertEquals("calm", kept.ttsInstructions);
        assertEquals(Double.valueOf(0.4), kept.chatTemperature);

        CloudVoiceSettings cleared = CloudVoiceSettings.merge(
                new JSONObject().put("ttsInstructions", "").put("chatTemperature", ""),
                stored, FAKE_ENCRYPT, FAKE_DECRYPT).settings;
        assertEquals("", cleared.ttsInstructions);
        assertNull(cleared.chatTemperature);
    }

    @Test
    public void aBadPostedTemperatureFailsTheSave() throws Exception {
        final JSONObject existing = fullStored();
        final JSONObject posted = new JSONObject().put("chatTemperature", 3);
        assertInvalid("Temperature must be a number from 0 to 2.",
                () -> CloudVoiceSettings.merge(posted, existing,
                        FAKE_ENCRYPT, FAKE_DECRYPT));
    }

    @Test
    public void theNewValuesRoundTripThroughPutIntoAndFromSection() throws Exception {
        CloudVoiceSettings settings = new CloudVoiceSettings(
                "stt-model", "http://192.168.1.20:11434", "stt-secret",
                "tts-model", "Nova", "http://192.168.1.20:11434", "tts-secret",
                "calm\nand slow", 0.7);
        JSONObject section = new JSONObject();
        settings.putInto(section, enc("stt-secret"), enc("tts-secret"));
        CloudVoiceSettings loaded = CloudVoiceSettings.fromSection(section, FAKE_DECRYPT);
        assertEquals("calm\nand slow", loaded.ttsInstructions);
        assertEquals(Double.valueOf(0.7), loaded.chatTemperature);

        // A cleared temperature is written as "" and loads as not set.
        CloudVoiceSettings cleared = new CloudVoiceSettings(
                "stt-model", "http://192.168.1.20:11434", "stt-secret",
                "tts-model", "Nova", "http://192.168.1.20:11434", "tts-secret",
                "", null);
        JSONObject clearedSection = new JSONObject();
        cleared.putInto(clearedSection, enc("stt-secret"), enc("tts-secret"));
        assertEquals("", clearedSection.optString("chatTemperature"));
        assertNull(CloudVoiceSettings.fromSection(clearedSection, FAKE_DECRYPT)
                .chatTemperature);
    }

    @Test
    public void aCorruptStoredNewValueLoadsAsNotSet() throws Exception {
        CloudVoiceSettings badTemperature = CloudVoiceSettings.fromSection(
                stored("stt-model", "http://192.168.1.20:11434", enc("stt-secret"),
                        "tts-model", "Nova", "http://192.168.1.20:11434",
                        enc("tts-secret"))
                        .put("chatTemperature", "abc"),
                FAKE_DECRYPT);
        assertNull(badTemperature.chatTemperature);

        CloudVoiceSettings outOfRange = CloudVoiceSettings.fromSection(
                stored("stt-model", "http://192.168.1.20:11434", enc("stt-secret"),
                        "tts-model", "Nova", "http://192.168.1.20:11434",
                        enc("tts-secret"))
                        .put("chatTemperature", 5),
                FAKE_DECRYPT);
        assertNull(outOfRange.chatTemperature);

        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 501; i++) tooLong.append('a');
        CloudVoiceSettings badStyle = CloudVoiceSettings.fromSection(
                stored("stt-model", "http://192.168.1.20:11434", enc("stt-secret"),
                        "tts-model", "Nova", "http://192.168.1.20:11434",
                        enc("tts-secret"))
                        .put("ttsInstructions", tooLong.toString()),
                FAKE_DECRYPT);
        assertEquals("", badStyle.ttsInstructions);
    }

    @Test
    public void publicJsonHasBothNewValuesWhenSet() throws Exception {
        CloudVoiceSettings settings = new CloudVoiceSettings(
                "stt-model", "http://192.168.1.20:11434", "stt-secret",
                "tts-model", "Nova", "http://192.168.1.20:11434", "tts-secret",
                "calm", 0.5);
        JSONObject json = new JSONObject();
        settings.writePublicJson(json);
        assertEquals("calm", json.optString("ttsInstructions"));
        assertEquals(0.5, json.optDouble("chatTemperature"), 0.0);
        assertFalse(json.has("sttApiKey"));
        assertFalse(json.has("ttsApiKey"));
    }
}
