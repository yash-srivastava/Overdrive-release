package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
    public void putIntoWritesAllSevenValues() throws Exception {
        CloudVoiceSettings settings = new CloudVoiceSettings(
                "stt-model", "http://192.168.1.20:11434", "stt-secret",
                "tts-model", "Nova", "http://192.168.1.20:11434", "tts-secret");
        JSONObject section = new JSONObject();
        settings.putInto(section, enc("stt-secret"), enc("tts-secret"));
        assertEquals("stt-model", section.optString("sttModel"));
        assertEquals("http://192.168.1.20:11434", section.optString("sttBaseUrl"));
        assertEquals("ENC:stt-secret", section.optString("sttApiKey"));
        assertEquals("tts-model", section.optString("ttsModel"));
        assertEquals("Nova", section.optString("ttsVoice"));
        assertEquals("http://192.168.1.20:11434", section.optString("ttsBaseUrl"));
        assertEquals("ENC:tts-secret", section.optString("ttsApiKey"));
        assertEquals(7, section.length());
    }
}
