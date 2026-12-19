package com.overdrive.app.genai;

import com.overdrive.app.byd.cloud.crypto.CredentialCipher;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.UnaryOperator;

/**
 * Cloud speech settings for the {@code openai_compatible} provider: the car's
 * recording is transcribed and the reply is spoken by the provider.
 *
 * <p>Every value is optional. A blank base URL means "use the provider above"
 * with its key and headers; a base URL of its own uses only its own key, never
 * the main key or the main headers. The keys follow the same credential path as
 * the main API key: device-bound encryption, erased when their base URL goes
 * blank or their origin changes without a new key.
 */
public final class CloudVoiceSettings {

    public static final String STT_MODEL = "sttModel";
    public static final String STT_BASE_URL = "sttBaseUrl";
    public static final String STT_API_KEY = "sttApiKey";
    public static final String TTS_MODEL = "ttsModel";
    public static final String TTS_VOICE = "ttsVoice";
    public static final String TTS_BASE_URL = "ttsBaseUrl";
    public static final String TTS_API_KEY = "ttsApiKey";

    private static final int MAX_CLOUD_VOICE_CHARS = 80;

    public static final CloudVoiceSettings EMPTY =
            new CloudVoiceSettings("", "", "", "", "", "", "");

    public final String sttModel;
    public final String sttBaseUrl;
    public final String sttApiKey;
    public final String ttsModel;
    public final String ttsVoice;
    public final String ttsBaseUrl;
    public final String ttsApiKey;

    /**
     * Validates and stores the values. A base URL is normalised the way an
     * openai_compatible base URL is, a model through {@code cleanModel}, and
     * the voice through {@link #cleanCloudVoice}; each throws
     * {@link GenAiConfig.InvalidSetting} on an invalid value.
     */
    CloudVoiceSettings(String sttModel, String sttBaseUrl, String sttApiKey,
                       String ttsModel, String ttsVoice, String ttsBaseUrl,
                       String ttsApiKey) {
        this.sttModel = GenAiConfig.cleanModel(sttModel);
        this.sttBaseUrl = normalize(sttBaseUrl);
        this.sttApiKey = sttApiKey == null ? "" : sttApiKey;
        this.ttsModel = GenAiConfig.cleanModel(ttsModel);
        this.ttsVoice = cleanCloudVoice(ttsVoice);
        this.ttsBaseUrl = normalize(ttsBaseUrl);
        this.ttsApiKey = ttsApiKey == null ? "" : ttsApiKey;
    }

    /**
     * Load the stored values. The keys are decrypted with {@code decrypt}
     * (the real cipher on the device); a stored value that no longer validates
     * loads as blank so one corrupt field cannot take the whole section down.
     */
    public static CloudVoiceSettings fromSection(JSONObject section,
            UnaryOperator<String> decrypt) {
        JSONObject s = section == null ? new JSONObject() : section;
        return new CloudVoiceSettings(
                lenientModel(s.optString(STT_MODEL, "")),
                lenientUrl(s.optString(STT_BASE_URL, "")),
                decrypt.apply(s.optString(STT_API_KEY, "")),
                lenientModel(s.optString(TTS_MODEL, "")),
                lenientVoice(s.optString(TTS_VOICE, "")),
                lenientUrl(s.optString(TTS_BASE_URL, "")),
                decrypt.apply(s.optString(TTS_API_KEY, "")));
    }

    /**
     * Resolve a save input against the stored values. An absent setting keeps
     * the stored value; a blank one clears it, so a field can be emptied. A
     * posted value is validated (an invalid one fails the save).
     *
     * <p>The keys are decided on the STORED text, like the main API key: the
     * stored ENC: value is carried through untouched unless the clear flag is
     * set, the base URL goes blank, the origin changes without a new key, or a
     * new non-blank key is typed. Only a newly typed key is encrypted (with a
     * round-trip check). {@code sttStoredKey}/{@code ttsStoredKey} are null
     * when a typed key could not be protected; the caller must abort the save.
     */
    public static MergeResult merge(JSONObject input, JSONObject existing,
            UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        JSONObject in = input == null ? new JSONObject() : input;
        JSONObject ex = existing == null ? new JSONObject() : existing;
        CloudVoiceSettings stored = fromSection(ex, decrypt);

        String sttBaseUrl = in.has(STT_BASE_URL)
                ? normalize(in.optString(STT_BASE_URL, "")) : stored.sttBaseUrl;
        String ttsBaseUrl = in.has(TTS_BASE_URL)
                ? normalize(in.optString(TTS_BASE_URL, "")) : stored.ttsBaseUrl;
        boolean sttOriginMoved = !sttBaseUrl.isEmpty()
                && !GenAiConfig.sameCredentialOrigin(stored.sttBaseUrl, sttBaseUrl);
        boolean ttsOriginMoved = !ttsBaseUrl.isEmpty()
                && !GenAiConfig.sameCredentialOrigin(stored.ttsBaseUrl, ttsBaseUrl);

        String sttModel = in.has(STT_MODEL)
                ? GenAiConfig.cleanModel(in.optString(STT_MODEL, ""))
                : stored.sttModel;
        String ttsModel = in.has(TTS_MODEL)
                ? GenAiConfig.cleanModel(in.optString(TTS_MODEL, ""))
                : stored.ttsModel;
        String ttsVoice = in.has(TTS_VOICE)
                ? cleanCloudVoice(in.optString(TTS_VOICE, ""))
                : stored.ttsVoice;

        String sttStoredKey = resolveStoredKey(in, ex, STT_API_KEY,
                "clearSttApiKey", sttBaseUrl, sttOriginMoved, encrypt, decrypt);
        String ttsStoredKey = resolveStoredKey(in, ex, TTS_API_KEY,
                "clearTtsApiKey", ttsBaseUrl, ttsOriginMoved, encrypt, decrypt);

        CloudVoiceSettings settings = new CloudVoiceSettings(
                sttModel, sttBaseUrl,
                sttStoredKey == null ? "" : decrypt.apply(sttStoredKey),
                ttsModel, ttsVoice, ttsBaseUrl,
                ttsStoredKey == null ? "" : decrypt.apply(ttsStoredKey));
        return new MergeResult(settings, sttStoredKey, ttsStoredKey);
    }

    /**
     * The stored key text to write. Kept byte for byte when untouched; ""
     * when erased; the encrypted new key when one was typed; null when that
     * encryption could not be verified.
     */
    private static String resolveStoredKey(JSONObject input, JSONObject existing,
            String name, String clearFlag, String newBaseUrl, boolean originMoved,
            UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        if (input.optBoolean(clearFlag, false)) return "";
        boolean hasNew = input.has(name)
                && !input.optString(name, "").trim().isEmpty();
        // A key typed while its own base URL is blank would be sent nowhere.
        if (hasNew && newBaseUrl.isEmpty()) {
            throw new GenAiConfig.InvalidSetting("config_voice_key_needs_url",
                    "A speech API key needs its own base URL.");
        }
        // A blank base URL means "use the provider above", so its own key is
        // dropped; an origin change keeps the key only when a new one is typed.
        if (newBaseUrl.isEmpty() || (originMoved && !hasNew)) return "";
        if (!hasNew) return existing.optString(name, "");
        String plain = input.optString(name, "").trim();
        if (plain.length() > GenAiConfig.MAX_API_KEY_CHARS) {
            throw new GenAiConfig.InvalidSetting("config_api_key_too_long",
                    "API key is too long.");
        }
        String encrypted = encrypt.apply(plain);
        if (!CredentialCipher.isEncrypted(encrypted)
                || !plain.equals(decrypt.apply(encrypted))) {
            return null;
        }
        return encrypted;
    }

    /** Write all seven values; the section writer merges per key. */
    public void putInto(JSONObject section, String sttStoredKey, String ttsStoredKey)
            throws JSONException {
        section.put(STT_MODEL, sttModel);
        section.put(STT_BASE_URL, sttBaseUrl);
        section.put(STT_API_KEY, sttStoredKey);
        section.put(TTS_MODEL, ttsModel);
        section.put(TTS_VOICE, ttsVoice);
        section.put(TTS_BASE_URL, ttsBaseUrl);
        section.put(TTS_API_KEY, ttsStoredKey);
    }

    /**
     * Write the public values straight into {@code out}; the decrypted keys
     * never leave the daemon, only their presence.
     */
    public void writePublicJson(JSONObject out) {
        try {
            out.put(STT_MODEL, sttModel);
            out.put(STT_BASE_URL, sttBaseUrl);
            out.put(TTS_MODEL, ttsModel);
            out.put(TTS_VOICE, ttsVoice);
            out.put(TTS_BASE_URL, ttsBaseUrl);
            out.put(STT_API_KEY + "Configured", !sttApiKey.isEmpty());
            out.put(TTS_API_KEY + "Configured", !ttsApiKey.isEmpty());
        } catch (Exception ignored) {
        }
    }

    /** Normalises a base URL like an openai_compatible one; "" stays "". */
    private static String normalize(String raw) {
        return GenAiConfig.normalizeBaseUrlOrDefault(raw,
                GenAiConfig.PROVIDER_OPENAI_COMPATIBLE);
    }

    /** Load path: a stored URL that no longer validates loads as blank. */
    private static String lenientUrl(String raw) {
        try {
            return normalize(raw);
        } catch (Exception e) {
            return "";
        }
    }

    /** Load path: a stored model that no longer validates loads as blank. */
    private static String lenientModel(String raw) {
        try {
            return GenAiConfig.cleanModel(raw);
        } catch (Exception e) {
            return "";
        }
    }

    /** Load path: a stored voice that no longer validates loads as blank. */
    private static String lenientVoice(String raw) {
        try {
            return cleanCloudVoice(raw);
        } catch (Exception e) {
            return "";
        }
    }

    /** Trimmed, at most 80 characters, no control characters, case kept. */
    static String cleanCloudVoice(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > MAX_CLOUD_VOICE_CHARS) {
            throw new GenAiConfig.InvalidSetting("config_voice_too_long",
                    "Voice name is too long.");
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new GenAiConfig.InvalidSetting("config_voice_invalid_chars",
                        "Voice name contains invalid characters.");
            }
        }
        return value;
    }

    /** A resolved save: the plain settings for the candidate plus the stored key texts. */
    public static final class MergeResult {
        public final CloudVoiceSettings settings;
        /** null when a typed key could not be protected; the save must abort. */
        public final String sttStoredKey;
        public final String ttsStoredKey;

        MergeResult(CloudVoiceSettings settings, String sttStoredKey,
                String ttsStoredKey) {
            this.settings = settings;
            this.sttStoredKey = sttStoredKey;
            this.ttsStoredKey = ttsStoredKey;
        }
    }
}
