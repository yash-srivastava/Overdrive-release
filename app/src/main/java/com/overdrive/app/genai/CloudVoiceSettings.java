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
    public static final String TTS_INSTRUCTIONS = "ttsInstructions";
    public static final String CHAT_TEMPERATURE = "chatTemperature";

    private static final int MAX_CLOUD_VOICE_CHARS = 80;
    private static final int MAX_SPEAKING_STYLE_CHARS = 500;

    public static final CloudVoiceSettings EMPTY =
            new CloudVoiceSettings("", "", "", "", "", "", "", "", null);

    public final String sttModel;
    public final String sttBaseUrl;
    public final String sttApiKey;
    public final String ttsModel;
    public final String ttsVoice;
    public final String ttsBaseUrl;
    public final String ttsApiKey;
    /** Optional speaking style sent with the speech request; "" when not set. */
    public final String ttsInstructions;
    /** Optional chat temperature, 0 to 2; null when not set. */
    public final Double chatTemperature;
    /** The optional web search of cloud voice; off by default. */
    public final CloudSearchSettings search;

    /**
     * Validates and stores the values. A base URL is normalised the way an
     * openai_compatible base URL is, a model through {@code cleanModel}, the
     * voice through {@link #cleanCloudVoice}, the speaking style through
     * {@link #cleanSpeakingStyle} and the temperature through
     * {@link #parseTemperature}; each throws {@link GenAiConfig.InvalidSetting}
     * on an invalid value.
     */
    CloudVoiceSettings(String sttModel, String sttBaseUrl, String sttApiKey,
                       String ttsModel, String ttsVoice, String ttsBaseUrl,
                       String ttsApiKey, String ttsInstructions,
                       Double chatTemperature) {
        this(sttModel, sttBaseUrl, sttApiKey, ttsModel, ttsVoice, ttsBaseUrl,
                ttsApiKey, ttsInstructions, chatTemperature,
                CloudSearchSettings.EMPTY);
    }

    /** As above, with the web search settings. */
    CloudVoiceSettings(String sttModel, String sttBaseUrl, String sttApiKey,
                       String ttsModel, String ttsVoice, String ttsBaseUrl,
                       String ttsApiKey, String ttsInstructions,
                       Double chatTemperature, CloudSearchSettings search) {
        this.sttModel = GenAiConfig.cleanModel(sttModel);
        this.sttBaseUrl = normalize(sttBaseUrl);
        this.sttApiKey = sttApiKey == null ? "" : sttApiKey;
        this.ttsModel = GenAiConfig.cleanModel(ttsModel);
        this.ttsVoice = cleanCloudVoice(ttsVoice);
        this.ttsBaseUrl = normalize(ttsBaseUrl);
        this.ttsApiKey = ttsApiKey == null ? "" : ttsApiKey;
        this.ttsInstructions = cleanSpeakingStyle(ttsInstructions);
        this.chatTemperature = parseTemperature(chatTemperature);
        this.search = search == null ? CloudSearchSettings.EMPTY : search;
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
                decrypt.apply(s.optString(TTS_API_KEY, "")),
                lenientStyle(s.optString(TTS_INSTRUCTIONS, "")),
                lenientTemperature(s.opt(CHAT_TEMPERATURE)),
                CloudSearchSettings.fromSection(s, decrypt));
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
     * round-trip check). {@code sttStoredKey}/{@code ttsStoredKey}/
     * {@code searchStoredKey} are null when a typed key could not be protected;
     * the caller must abort the save.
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
        String ttsInstructions = in.has(TTS_INSTRUCTIONS)
                ? cleanSpeakingStyle(in.optString(TTS_INSTRUCTIONS, ""))
                : stored.ttsInstructions;
        Double chatTemperature = in.has(CHAT_TEMPERATURE)
                ? parseTemperature(in.opt(CHAT_TEMPERATURE))
                : stored.chatTemperature;

        String sttStoredKey = resolveStoredKey(in, ex, STT_API_KEY,
                "clearSttApiKey", sttBaseUrl, sttOriginMoved, encrypt, decrypt);
        String ttsStoredKey = resolveStoredKey(in, ex, TTS_API_KEY,
                "clearTtsApiKey", ttsBaseUrl, ttsOriginMoved, encrypt, decrypt);
        CloudSearchSettings.MergeResult search = CloudSearchSettings.merge(
                in, ex, encrypt, decrypt);

        CloudVoiceSettings settings = new CloudVoiceSettings(
                sttModel, sttBaseUrl,
                sttStoredKey == null ? "" : decrypt.apply(sttStoredKey),
                ttsModel, ttsVoice, ttsBaseUrl,
                ttsStoredKey == null ? "" : decrypt.apply(ttsStoredKey),
                ttsInstructions, chatTemperature, search.settings);
        return new MergeResult(settings, sttStoredKey, ttsStoredKey,
                search.storedKey);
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

    /** Write all nine values; the section writer merges per key. */
    public void putInto(JSONObject section, String sttStoredKey, String ttsStoredKey)
            throws JSONException {
        section.put(STT_MODEL, sttModel);
        section.put(STT_BASE_URL, sttBaseUrl);
        section.put(STT_API_KEY, sttStoredKey);
        section.put(TTS_MODEL, ttsModel);
        section.put(TTS_VOICE, ttsVoice);
        section.put(TTS_BASE_URL, ttsBaseUrl);
        section.put(TTS_API_KEY, ttsStoredKey);
        section.put(TTS_INSTRUCTIONS, ttsInstructions);
        // "" rather than omitting it, so a cleared temperature overwrites the old one.
        if (chatTemperature == null) {
            section.put(CHAT_TEMPERATURE, "");
        } else {
            section.put(CHAT_TEMPERATURE, chatTemperature.doubleValue());
        }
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
            out.put(TTS_INSTRUCTIONS, ttsInstructions);
            if (chatTemperature == null) {
                out.put(CHAT_TEMPERATURE, "");
            } else {
                out.put(CHAT_TEMPERATURE, chatTemperature.doubleValue());
            }
            out.put(STT_API_KEY + "Configured", !sttApiKey.isEmpty());
            out.put(TTS_API_KEY + "Configured", !ttsApiKey.isEmpty());
            search.writePublicJson(out);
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

    /** Load path: a stored speaking style that no longer validates loads as blank. */
    private static String lenientStyle(String raw) {
        try {
            return cleanSpeakingStyle(raw);
        } catch (Exception e) {
            return "";
        }
    }

    /** Load path: a stored temperature that no longer validates loads as not set. */
    private static Double lenientTemperature(Object raw) {
        try {
            return parseTemperature(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Trimmed, line breaks normalised to {@code \n}, at most 500 characters, and
     * no other ISO control character. Line breaks are allowed: the owner may write
     * a few lines.
     */
    static String cleanSpeakingStyle(String raw) {
        String value = raw == null ? "" : raw.trim();
        value = value.replace("\r\n", "\n").replace('\r', '\n');
        if (value.length() > MAX_SPEAKING_STYLE_CHARS) {
            throw new GenAiConfig.InvalidSetting("config_style_too_long",
                    "Speaking style is too long.");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\n' && Character.isISOControl(c)) {
                throw new GenAiConfig.InvalidSetting("config_style_invalid_chars",
                        "Speaking style contains invalid characters.");
            }
        }
        return value;
    }

    /**
     * A chat temperature from 0 to 2, or null when it is not set. "Not set" is a
     * missing value, JSON null, or a blank string. Anything else that is not a
     * finite number in range is refused; a value is never clamped.
     */
    static Double parseTemperature(Object raw) {
        // JSON null is written as the JSONObject.NULL sentinel, not a Java null.
        if (raw == null || raw == JSONObject.NULL) return null;
        Double value;
        if (raw instanceof Number) {
            value = ((Number) raw).doubleValue();
        } else if (raw instanceof String) {
            String text = ((String) raw).trim();
            if (text.isEmpty()) return null;
            try {
                value = Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw invalidTemperature();
            }
        } else {
            throw invalidTemperature();
        }
        if (!isFinite(value) || value < 0.0 || value > 2.0) {
            throw invalidTemperature();
        }
        return value;
    }

    private static boolean isFinite(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    private static GenAiConfig.InvalidSetting invalidTemperature() {
        return new GenAiConfig.InvalidSetting("config_temperature_invalid",
                "Temperature must be a number from 0 to 2.");
    }

    /** A resolved save: the plain settings for the candidate plus the stored key texts. */
    public static final class MergeResult {
        public final CloudVoiceSettings settings;
        /** null when a typed key could not be protected; the save must abort. */
        public final String sttStoredKey;
        public final String ttsStoredKey;
        /** The web search key text; null when a typed key could not be protected. */
        public final String searchStoredKey;

        MergeResult(CloudVoiceSettings settings, String sttStoredKey,
                String ttsStoredKey, String searchStoredKey) {
            this.settings = settings;
            this.sttStoredKey = sttStoredKey;
            this.ttsStoredKey = ttsStoredKey;
            this.searchStoredKey = searchStoredKey;
        }
    }
}
